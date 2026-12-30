package one.meshcore.tools.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.backup.SavedTracePathDto
import one.meshcore.backup.TracePathRunDto
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.chat.ui.formatMessageDetailDateTime
import one.meshcore.contact.relativeAgeLabel
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.pathedit.ui.AddHopPickerScreen
import one.meshcore.tools.dismissResult
import one.meshcore.tools.loadSavedPath
import one.meshcore.tools.publishSavedPaths
import one.meshcore.tools.reloadSaved
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TracePathBuilder
import one.meshcore.trace.TraceResult
import one.meshcore.trace.averageRoundTripMs
import one.meshcore.trace.bestRoundTripMs
import one.meshcore.trace.chunkedHexPath
import one.meshcore.trace.isDistanceUsingDeviceLocationFallback
import one.meshcore.trace.lastRunDate
import one.meshcore.trace.recentRTTs
import one.meshcore.trace.runCount
import one.meshcore.trace.runsNewestFirst
import one.meshcore.trace.savedPathHealthLabel
import one.meshcore.trace.sparklineDescription
import one.meshcore.trace.successRate
import one.meshcore.trace.successfulRunsOldestFirst
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AppHaptics
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PathHopChipRow
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.durationMsLabel
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuRole

@Composable
internal fun TracePathCovers(
    ui: TracePathUiState,
    context: TracePathPaneContext,
    builder: TracePathBuilder,
    scope: CoroutineScope,
    haptics: AppHaptics,
    resetPath: () -> Unit,
) {
    val overlayNavigator = LocalShellOverlayNavigator.current
    val owner = ui.model.owner()
    val isCurrentOwner = { ui.model.owns(owner) }
    val saveFailed = stringResource(R.string.contacts_trace_map_save_failed_message)
    val loadFailed = stringResource(R.string.tools_saved_paths_load_failed)
    val renameFailed = stringResource(R.string.tools_saved_paths_rename_failed)
    val deleteFailed = stringResource(R.string.tools_saved_paths_delete_failed)
    val onDetailPath: (SavedTracePathDto?) -> Unit = { if (isCurrentOwner()) ui.detailPath = it }
    val onSavedPaths: (List<SavedTracePathDto>) -> Unit = { ui.model.publishSavedPaths(owner, it) }
    val onError: (String) -> Unit = { if (isCurrentOwner()) ui.errorMessage = it }

    TracePathResultCovers(
        showingListResults = ui.showingListResults,
        resultMatchesPath = context.resultMatchesPath,
        result = ui.result,
        mapMode = ui.mapMode,
        batchResults = ui.batchResults,
        isRunning = ui.isRunning,
        onDismissListResults = {
            ui.model.dismissResult()
            ui.showingListResults = false
        },
        showingDistanceInfo = ui.showingDistanceInfo,
        onDismissDistance = { ui.showingDistanceInfo = false },
        onShowDistanceInfo = { ui.showingDistanceInfo = true },
        matchingSaved = context.matchingSaved,
        onOpenSavedDetail = {
            context.matchingSaved?.let { saved ->
                if (overlayNavigator != null) {
                    overlayNavigator.push(ShellOverlayRoute.SavedPathDetail(saved.id.value))
                } else {
                    onDetailPath(saved)
                }
            }
        },
        batchEnabled = ui.batchEnabled,
        batchCount = ui.batchCount,
    )
    TracePathHopPickerCover(
        showHopPicker = ui.showHopPicker,
        builder = builder,
        onDismiss = {
            ui.showHopPicker = false
            ui.errorMessage = null
        },
    )
    TracePathSaveNameCover(
        saveNameDraft = ui.saveNameDraft,
        onSaveNameDraft = { ui.saveNameDraft = it },
        savedPathStore = context.savedPathStore,
        radioId = { owner.radioId },
        isCurrentOwner = isCurrentOwner,
        scope = scope,
        hashSize = context.hashSize,
        batchEnabled = ui.batchEnabled,
        batchResults = ui.batchResults,
        result = ui.result,
        isAutoReturn = ui.autoReturn,
        haptics = haptics,
        onReloadSaved = { ui.model.reloadSaved(owner) },
        onSaveSucceeded = { ui.showingSaveSuccess = true },
        onSaveFailed = { ui.showingSaveFailed = true },
    )
    TracePathSaveOutcomeDialogs(
        showingSaveSuccess = ui.showingSaveSuccess,
        onDismissSaveSuccess = { ui.showingSaveSuccess = false },
        showingSaveFailed = ui.showingSaveFailed,
        saveFailedMessage = saveFailed,
        onDismissSaveFailed = { ui.showingSaveFailed = false },
        showingClearPath = ui.showingClearPath,
        onDismissClearPath = { ui.showingClearPath = false },
        onResetPath = resetPath,
    )
    TracePathErrorCover(
        errorMessage = ui.errorMessage,
        loadFailedMessage = loadFailed,
        renameFailedMessage = renameFailed,
        deleteFailedMessage = deleteFailed,
        onDismiss = { ui.errorMessage = null },
    )
    TracePathSavedPathsCover(
        showingSavedPaths = ui.showingSavedPaths,
        savedPaths = ui.savedPaths,
        nowSeconds = context.nowSeconds,
        onDismissSavedPaths = { ui.showingSavedPaths = false },
        onSelectSavedPath = { path ->
            ui.model.loadSavedPath(path)
            ui.errorMessage = null
            ui.showingSavedPaths = false
        },
        onStartRename = { path ->
            ui.renamePath = path
            ui.renameDraft = path.name
        },
        onAskDelete = { ui.deleteConfirm = it },
        detailPath = ui.detailPath,
        onDismissDetail = { ui.detailPath = null },
        onLoadDetail = { path ->
            ui.model.loadSavedPath(path)
            ui.errorMessage = null
            ui.detailPath = null
        },
    )
    TracePathRenameCover(
        renameDraft = ui.renameDraft,
        renamePath = ui.renamePath,
        onRenameDraft = { ui.renameDraft = it },
        onRenamePath = { ui.renamePath = it },
        savedPathStore = context.savedPathStore,
        scope = scope,
        detailPath = ui.detailPath,
        onDetailPath = onDetailPath,
        onSavedPaths = onSavedPaths,
        onError = onError,
        loadFailedMessage = loadFailed,
        renameFailedMessage = renameFailed,
        radioId = { owner.radioId },
        isCurrentOwner = isCurrentOwner,
    )
    TracePathDeleteCover(
        deleteConfirm = ui.deleteConfirm,
        onDismissDelete = { ui.deleteConfirm = null },
        savedPathStore = context.savedPathStore,
        scope = scope,
        radioId = { owner.radioId },
        isCurrentOwner = isCurrentOwner,
        onSavedPaths = onSavedPaths,
        onError = onError,
        onDetailPath = onDetailPath,
        loadFailedMessage = loadFailed,
        deleteFailedMessage = deleteFailed,
    )
}

@Composable
internal fun TracePathSavedPathsCover(
    showingSavedPaths: Boolean,
    savedPaths: List<SavedTracePathDto>,
    nowSeconds: Long,
    onDismissSavedPaths: () -> Unit,
    onSelectSavedPath: (SavedTracePathDto) -> Unit,
    onStartRename: (SavedTracePathDto) -> Unit,
    onAskDelete: (SavedTracePathDto) -> Unit,
    detailPath: SavedTracePathDto?,
    onDismissDetail: () -> Unit,
    onLoadDetail: (SavedTracePathDto) -> Unit,
) {
    if (showingSavedPaths) {
        SavedPathsListSheet(
            paths = savedPaths,
            nowSeconds = nowSeconds,
            onDismiss = onDismissSavedPaths,
            onSelect = onSelectSavedPath,
            onRename = onStartRename,
            onDelete = onAskDelete,
        )
    }
    detailPath?.let { path ->
        SavedPathDetailSheet(
            path = path,
            onDismiss = onDismissDetail,
            onLoad = { onLoadDetail(path) },
            onRename = { onStartRename(path) },
            onDelete = { onAskDelete(path) },
        )
    }
}

@Composable
internal fun TracePathRenameCover(
    renameDraft: String?,
    renamePath: SavedTracePathDto?,
    onRenameDraft: (String?) -> Unit,
    onRenamePath: (SavedTracePathDto?) -> Unit,
    savedPathStore: SavedTracePathStore?,
    scope: CoroutineScope,
    detailPath: SavedTracePathDto?,
    onDetailPath: (SavedTracePathDto?) -> Unit,
    onSavedPaths: (List<SavedTracePathDto>) -> Unit,
    onError: (String) -> Unit,
    loadFailedMessage: String,
    renameFailedMessage: String,
    radioId: () -> Uuid?,
    isCurrentOwner: () -> Boolean,
) {
    renameDraft?.let { draft ->
        val path = renamePath
        if (path != null) {
            AlertDialog(
                onDismissRequest = {
                    onRenameDraft(null)
                    onRenamePath(null)
                },
                title = { Text(stringResource(R.string.contacts_saved_paths_rename_title)) },
                text = {
                    AppOutlinedTextField(
                        value = draft,
                        onValueChange = { onRenameDraft(it) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val store = savedPathStore ?: return@TextButton
                            val name = draft.trim().ifBlank { path.name }
                            scope.launch {
                                renameSavedTracePath(
                                    TracePathRenameRequest(
                                        store = store,
                                        pathId = path.id,
                                        name = name,
                                        radioId = radioId,
                                        isCurrentOwner = isCurrentOwner,
                                        detailPathId = detailPath?.id,
                                        loadFailedMessage = loadFailedMessage,
                                        renameFailedMessage = renameFailedMessage,
                                        onSavedPaths = onSavedPaths,
                                        onError = onError,
                                        onDetailPath = onDetailPath,
                                    ),
                                )
                                if (!isCurrentOwner()) return@launch
                                onRenameDraft(null)
                                onRenamePath(null)
                            }
                        },
                    ) {
                        Text(stringResource(R.string.contacts_common_save))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            onRenameDraft(null)
                            onRenamePath(null)
                        },
                    ) {
                        Text(stringResource(R.string.contacts_common_cancel))
                    }
                },
            )
        }
    }
}

@Composable
internal fun TracePathDeleteCover(
    deleteConfirm: SavedTracePathDto?,
    onDismissDelete: () -> Unit,
    savedPathStore: SavedTracePathStore?,
    scope: CoroutineScope,
    radioId: () -> Uuid?,
    isCurrentOwner: () -> Boolean,
    onSavedPaths: (List<SavedTracePathDto>) -> Unit,
    onError: (String) -> Unit,
    onDetailPath: (SavedTracePathDto?) -> Unit,
    loadFailedMessage: String,
    deleteFailedMessage: String,
) {
    deleteConfirm?.let { path ->
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_saved_paths_delete_title),
            message = formatTemplate(
                stringResource(R.string.contacts_saved_paths_delete_message),
                listOf(path.name),
            ),
            confirmLabel = stringResource(R.string.contacts_common_delete),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                val store = savedPathStore ?: return@ConfirmAlertDialog
                scope.launch {
                    confirmSavedTracePathDelete(
                        TracePathDeleteRequest(
                            store = store,
                            pathId = path.id,
                            radioId = radioId,
                            isCurrentOwner = isCurrentOwner,
                            loadFailedMessage = loadFailedMessage,
                            deleteFailedMessage = deleteFailedMessage,
                            onSavedPaths = onSavedPaths,
                            onError = onError,
                            onDetailPath = onDetailPath,
                        ),
                    )
                    if (isCurrentOwner()) onDismissDelete()
                }
            },
            onDismiss = onDismissDelete,
        )
    }
}

@Composable
internal fun SavedPathDetailSheet(
    path: SavedTracePathDto,
    onDismiss: () -> Unit,
    onLoad: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    ShellCoverDialog(onDismiss = onDismiss, title = path.name) { innerPadding ->
        SavedPathDetailBody(
            path = path,
            onLoad = onLoad,
            onRename = onRename,
            onDelete = onDelete,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
internal fun SavedPathDetailOverlayScaffold(
    path: SavedTracePathDto,
    onDismiss: () -> Unit,
    onLoad: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    ShellCoverScaffold(onDismiss = onDismiss, title = path.name) { innerPadding ->
        SavedPathDetailBody(
            path = path,
            onLoad = onLoad,
            onRename = onRename,
            onDelete = onDelete,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
private fun SavedPathDetailBody(
    path: SavedTracePathDto,
    onLoad: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedRun by remember { mutableStateOf<TracePathRunDto?>(null) }
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = PreferenceHubTopPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PreferenceHubCard(
            title = stringResource(R.string.contacts_path_detail_path),
        ) {
            Column(Modifier.padding(PreferenceHubCardPadding)) {
                PathChipsRow(pathBytes = path.pathBytes, hashSize = path.hashSize)
            }
        }
        PreferenceHubCard(
            title = stringResource(R.string.contacts_path_detail_performance),
        ) {
            Column(
                Modifier.padding(PreferenceHubCardPadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val chartRuns = path.successfulRunsOldestFirst
                if (chartRuns.size >= 2) {
                    Text(
                        text = stringResource(R.string.contacts_path_detail_round_trip_ms),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SavedPathRunChart(
                        runs = chartRuns,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(modifier = Modifier.fillMaxWidth()) {
                    StatCell(
                        label = stringResource(R.string.contacts_path_detail_avg),
                        value = path.averageRoundTripMs?.let { durationMsLabel(it) } ?: "—",
                        modifier = Modifier.weight(1f),
                    )
                    StatCell(
                        label = stringResource(R.string.contacts_path_detail_best),
                        value = path.bestRoundTripMs?.let { durationMsLabel(it) } ?: "—",
                        modifier = Modifier.weight(1f),
                    )
                    StatCell(
                        label = stringResource(R.string.contacts_path_detail_success),
                        value = "${path.successRate}%",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.contacts_path_detail_history),
        ) {
            path.runsNewestFirst.forEach { run ->
                row(key = run.id) {
                    ListItem(
                        supportingContent = {
                            Column {
                                if (run.success) {
                                    Text(durationMsLabel(run.roundTripMs), fontFamily = FontFamily.Monospace)
                                    if (run.hopsSNR.isNotEmpty()) {
                                        val snrUnit = stringResource(
                                            R.string.remotenodes_remote_nodes_status_snr_badge_unit,
                                        )
                                        Text(
                                            text = run.hopsSNR.joinToString(", ") {
                                                formatSnr(it, snrUnit)
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                } else {
                                    Text(
                                        text = stringResource(R.string.contacts_path_detail_failed),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier
                                            .background(
                                                MaterialTheme.colorScheme.error.copy(
                                                    alpha = FAILED_RUN_CAPSULE_FILL_ALPHA,
                                                ),
                                                CircleShape,
                                            )
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth().clickable { selectedRun = run },
                    ) {
                        Text(
                            text = formatMessageDetailDateTime(
                                run.date,
                                formatter = LocalTimestampFormatter.current,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(onClick = onLoad, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.contacts_trace_list_run_trace))
            }
            OutlinedButton(onClick = onRename, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.contacts_saved_paths_rename))
            }
            OutlinedButton(
                onClick = onDelete,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text(stringResource(R.string.contacts_common_delete))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    selectedRun?.let { run ->
        TracePathRunDetailDialog(run = run, onDismiss = { selectedRun = null })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TracePathRunDetailDialog(run: TracePathRunDto, onDismiss: () -> Unit) {
    val status = if (run.success) {
        stringResource(R.string.contacts_path_detail_success)
    } else {
        stringResource(R.string.contacts_path_detail_failed)
    }
    one.meshcore.ui.McModalBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.contacts_path_detail_run_details),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
            )
            PreferenceHubSegmentedGroup(
                title = stringResource(R.string.contacts_path_detail_overview),
            ) {
                row {
                    ListItem(
                        supportingContent = {
                            Text(
                                formatMessageDetailDateTime(run.date, formatter = LocalTimestampFormatter.current),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    ) { Text(stringResource(R.string.contacts_path_detail_date)) }
                }
                row {
                    ListItem(
                        supportingContent = {
                            Text(
                                durationMsLabel(run.roundTripMs),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    ) { Text(stringResource(R.string.contacts_path_detail_round_trip)) }
                }
                row {
                    ListItem(
                        supportingContent = {
                            Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    ) { Text(stringResource(R.string.contacts_path_detail_status)) }
                }
            }
            if (run.success && run.hopsSNR.isNotEmpty()) {
                PreferenceHubSegmentedGroup(
                    title = stringResource(R.string.contacts_path_detail_per_hop_snr),
                ) {
                    run.hopsSNR.forEachIndexed { index, snr ->
                        row(key = index) {
                            val hopLabel = formatTemplate(
                                stringResource(R.string.contacts_path_detail_hop),
                                listOf(index + 1),
                            )
                            ListItem(
                                supportingContent = {
                                    Text(
                                        formatSnrLabel(snr),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            ) { Text(hopLabel) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PathChipsRow(pathBytes: ByteArray, hashSize: Int, modifier: Modifier = Modifier) {
    PathHopChipRow(
        hops = remember(pathBytes, hashSize) { hopHexStrings(pathBytes, hashSize) },
        modifier = modifier,
    )
}

internal fun hopHexStrings(pathBytes: ByteArray, hashSize: Int): List<String> {
    if (pathBytes.isEmpty() || hashSize <= 0) return emptyList()
    return chunkedHexPath(pathBytes, hashSize).split(',')
}

@Composable
private fun formatSnrLabel(snr: Double): String =
    formatSnr(snr, stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit))
private const val FAILED_RUN_CAPSULE_FILL_ALPHA = 0.2f

@Composable
internal fun SavedPathsListSheet(
    paths: List<SavedTracePathDto>,
    nowSeconds: Long,
    onDismiss: () -> Unit,
    onSelect: (SavedTracePathDto) -> Unit,
    onRename: (SavedTracePathDto) -> Unit,
    onDelete: (SavedTracePathDto) -> Unit,
) {
    ShellCoverDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.contacts_saved_paths_title),
    ) { padding ->
        SavedPathsListContent(
            paths = paths,
            nowSeconds = nowSeconds,
            onSelect = onSelect,
            onRename = onRename,
            onDelete = onDelete,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
internal fun SavedPathsListOverlayScaffold(
    paths: List<SavedTracePathDto>,
    nowSeconds: Long,
    onDismiss: () -> Unit,
    onSelect: (SavedTracePathDto) -> Unit,
    onRename: (SavedTracePathDto) -> Unit,
    onDelete: (SavedTracePathDto) -> Unit,
) {
    ShellCoverScaffold(
        onDismiss = onDismiss,
        title = stringResource(R.string.contacts_saved_paths_title),
    ) { padding ->
        SavedPathsListContent(
            paths = paths,
            nowSeconds = nowSeconds,
            onSelect = onSelect,
            onRename = onRename,
            onDelete = onDelete,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
private fun SavedPathsListContent(
    paths: List<SavedTracePathDto>,
    nowSeconds: Long,
    onSelect: (SavedTracePathDto) -> Unit,
    onRename: (SavedTracePathDto) -> Unit,
    onDelete: (SavedTracePathDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (paths.isEmpty()) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = PreferenceHubHorizontalPadding)
                .padding(top = PreferenceHubTopPadding, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            Icon(
                painter = painterResource(AppIcons.Bookmark),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.contacts_saved_paths_empty_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.contacts_saved_paths_empty_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    } else {
        Column(
            modifier = modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PreferenceHubHorizontalPadding)
                .padding(top = PreferenceHubTopPadding, bottom = 24.dp),
        ) {
            paths.forEach { path ->
                SavedPathListRow(
                    path = path,
                    nowSeconds = nowSeconds,
                    onSelect = { onSelect(path) },
                    onRename = { onRename(path) },
                    onDelete = { onDelete(path) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SavedPathListRow(
    path: SavedTracePathDto,
    nowSeconds: Long,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val runsLabel = pluralStringResource(
        R.plurals.android_contacts_saved_paths_runs,
        path.runCount,
        path.runCount,
    )
    val lastRun = path.lastRunDate?.let {
        formatTemplate(
            stringResource(R.string.contacts_saved_paths_last_run),
            listOf(relativeAgeLabel(it.toLong(), nowSeconds)),
        )
    }
    val subtitle = savedPathListSubtitle(runsLabel, lastRun, path.successRate)
    val healthLabel = savedPathHealthLabel(path)
    val recent = path.recentRTTs
    val trendLabel = if (recent.isEmpty()) null else sparklineDescription(recent)
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            supportingContent = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SAVED_PATH_ROW_SPARKLINE_GAP.dp),
                ) {
                    Text(text = subtitle, modifier = Modifier.weight(1f))
                    if (recent.isNotEmpty()) {
                        MiniSparkline(
                            values = recent,
                            modifier = Modifier
                                .width(SAVED_PATH_ROW_SPARKLINE_WIDTH.dp)
                                .height(SAVED_PATH_ROW_SPARKLINE_HEIGHT.dp),
                        )
                    }
                }
            },
            trailingContent = {
                AppIconButton(
                    icon = AppIcons.MoreVert,
                    contentDescription = stringResource(R.string.android_overflow_menu),
                    onClick = { menuOpen = true },
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onSelect,
                    onLongClick = { menuOpen = true },
                )
                .semantics(mergeDescendants = true) {
                    contentDescription = listOfNotNull(path.name, subtitle, healthLabel, trendLabel)
                        .joinToString(SAVED_PATH_SUBTITLE_SEPARATOR)
                },
        ) { Text(path.name) }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            McMenuItem(
                text = stringResource(R.string.contacts_saved_paths_rename),
                leadingIcon = AppIcons.Edit,
                onClick = {
                    menuOpen = false
                    onRename()
                },
            )
            McMenuItem(
                text = stringResource(R.string.contacts_common_delete),
                leadingIcon = AppIcons.Delete,
                role = McMenuRole.Destructive,
                onClick = {
                    menuOpen = false
                    onDelete()
                },
            )
        }
    }
}

private const val SAVED_PATH_SUBTITLE_SEPARATOR = ", "

internal const val SAVED_PATH_ROW_SPARKLINE_WIDTH = 50
internal const val SAVED_PATH_ROW_SPARKLINE_HEIGHT = 16
private const val SAVED_PATH_ROW_SPARKLINE_GAP = 8

internal fun savedPathListSubtitle(runsLabel: String, lastRun: String?, successRate: Int): String =
    listOfNotNull(runsLabel, lastRun, "$successRate%").joinToString(SAVED_PATH_SUBTITLE_SEPARATOR)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TracePathResultCovers(
    showingListResults: Boolean,
    resultMatchesPath: Boolean,
    result: TraceResult?,
    mapMode: Boolean,
    batchResults: List<TraceResult>,
    isRunning: Boolean,
    onDismissListResults: () -> Unit,
    showingDistanceInfo: Boolean,
    onDismissDistance: () -> Unit,
    onShowDistanceInfo: () -> Unit,
    matchingSaved: SavedTracePathDto? = null,
    onOpenSavedDetail: () -> Unit = {},
    batchEnabled: Boolean = false,
    batchCount: Int = MIN_BATCH_COUNT,
) {
    val hasListResultForPath = showingListResults && resultMatchesPath
    if (hasListResultForPath && result?.success == true && !mapMode) {
        McModalBottomSheet(onDismiss = onDismissListResults) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = PreferenceHubSectionGap),
            ) {
                Text(
                    text = stringResource(R.string.contacts_results_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(
                        horizontal = PreferenceHubHorizontalPadding,
                        vertical = PreferenceHubTopPadding,
                    ),
                )
                TraceResultSection(
                    result = result.takeIf { resultMatchesPath },
                    batchResults = batchResults,
                    isBatchInProgress = isRunning,
                    onShowDistanceInfo = onShowDistanceInfo,
                    wrapInCard = false,
                    matchingSaved = matchingSaved,
                    onOpenSavedDetail = onOpenSavedDetail,
                    batchEnabled = batchEnabled,
                    batchCount = batchCount,
                )
            }
        }
    }
    result?.takeIf { showingDistanceInfo && resultMatchesPath }?.let { current ->
        DistanceInfoDialog(
            result = current,
            isFallback = isDistanceUsingDeviceLocationFallback(current.hops),
            onDismiss = onDismissDistance,
        )
    }
}

@Composable
internal fun TracePathHopPickerCover(showHopPicker: Boolean, builder: TracePathBuilder, onDismiss: () -> Unit) {
    if (showHopPicker) {
        ShellCoverDialog(onDismiss = onDismiss) { _ ->
            AddHopPickerScreen(
                source = builder,
                onBack = onDismiss,
            )
        }
    }
}

@Composable
internal fun TracePathSaveNameCover(
    saveNameDraft: String?,
    onSaveNameDraft: (String?) -> Unit,
    savedPathStore: SavedTracePathStore?,
    radioId: () -> Uuid?,
    isCurrentOwner: () -> Boolean,
    scope: CoroutineScope,
    hashSize: Int,
    batchEnabled: Boolean,
    batchResults: List<TraceResult>,
    result: TraceResult?,
    isAutoReturn: Boolean = false,
    haptics: AppHaptics,
    onReloadSaved: suspend () -> Unit,
    onSaveSucceeded: () -> Unit,
    onSaveFailed: () -> Unit,
) {
    saveNameDraft?.let { draft ->
        TracePathSaveNameDialog(
            name = draft,
            onNameChange = { onSaveNameDraft(it) },
            onDismiss = { onSaveNameDraft(null) },
            onConfirm = {
                val store = savedPathStore
                val radio = radioId()
                if (store != null && radio != null && isCurrentOwner()) {
                    scope.launch {
                        val stored = runSavedTraceStore(false) {
                            persistCompletedTracePath(
                                store = store,
                                path = CompletedTracePath(
                                    radioID = radio,
                                    name = draft.trim(),
                                    hashSize = hashSize,
                                    batchResults = if (batchEnabled) batchResults else emptyList(),
                                    result = result,
                                    isAutoReturn = isAutoReturn,
                                ),
                                isCurrentOwner = isCurrentOwner,
                            )
                        }
                        if (!isCurrentOwner()) return@launch
                        onReloadSaved()
                        if (!isCurrentOwner()) return@launch
                        if (stored) {
                            haptics.success()
                            onSaveSucceeded()
                        } else {
                            onSaveFailed()
                        }
                        onSaveNameDraft(null)
                    }
                } else {
                    onSaveNameDraft(null)
                }
            },
        )
    }
}

@Composable
internal fun TracePathSaveOutcomeDialogs(
    showingSaveSuccess: Boolean,
    onDismissSaveSuccess: () -> Unit,
    showingSaveFailed: Boolean,
    saveFailedMessage: String,
    onDismissSaveFailed: () -> Unit,
    showingClearPath: Boolean,
    onDismissClearPath: () -> Unit,
    onResetPath: () -> Unit,
) {
    if (showingSaveSuccess) {
        AcknowledgedAlertDialog(
            title = stringResource(R.string.contacts_trace_map_saved_title),
            message = stringResource(R.string.contacts_trace_map_saved_message),
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = onDismissSaveSuccess,
        )
    }
    if (showingSaveFailed) {
        AcknowledgedAlertDialog(
            title = stringResource(R.string.contacts_trace_map_save_failed_title),
            message = saveFailedMessage,
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = onDismissSaveFailed,
        )
    }
    if (showingClearPath) {
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_trace_clear_path),
            message = stringResource(R.string.contacts_trace_clear_path_message),
            confirmLabel = stringResource(R.string.contacts_trace_clear_path),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                onResetPath()
                onDismissClearPath()
            },
            onDismiss = onDismissClearPath,
            confirmColor = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
internal fun TracePathErrorCover(
    errorMessage: String?,
    loadFailedMessage: String,
    renameFailedMessage: String,
    deleteFailedMessage: String,
    onDismiss: () -> Unit,
) {
    errorMessage?.let { message ->
        val savedPathFailure =
            message == loadFailedMessage ||
                message == renameFailedMessage ||
                message == deleteFailedMessage
        ThreadErrorDialog(
            message = message,
            onDismiss = onDismiss,
            dialogTitle = if (savedPathFailure) {
                null
            } else {
                stringResource(R.string.contacts_trace_failed)
            },
        )
    }
}
