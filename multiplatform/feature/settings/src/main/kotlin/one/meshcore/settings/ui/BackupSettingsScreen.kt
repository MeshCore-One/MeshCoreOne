package one.meshcore.settings.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import one.meshcore.backup.AppBackupError
import one.meshcore.backup.BackupExportSuccessSummary
import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.StagedBackup
import one.meshcore.backup.canCommitBackupImport
import one.meshcore.backup.formatBackupByteCount
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.chat.ui.formatMessageDetailDateTime
import one.meshcore.core.resources.R
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.ui.AnnounceOnAppear
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.LocalOverlayBackLock
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.PreferenceHubValueRow
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubFormScroll
import one.meshcore.ui.preferenceHubInset
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.rememberAppHaptics

@Composable
fun BackupSettingsScreen(
    isRadioConnected: Boolean,
    onExportConfirmed: suspend () -> BackupExportSuccessSummary? = { null },
    onImportFile: (suspend () -> StagedBackup?)? = null,
    onImportConfirmed: suspend (StagedBackup) -> BackupImportResult? = { null },
    workspace: BackupSettingsWorkspace? = null,
    modifier: Modifier = Modifier,
) {
    val state = workspace?.state ?: remember { BackupSettingsState() }
    val isBusy = state.isBusy
    val commitScope = workspace?.scope ?: rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val overlayNavigator = LocalShellOverlayNavigator.current

    LaunchedEffect(state.importResult) {
        if (backupImportRestored(state.importResult)) haptics.success()
    }
    LaunchedEffect(state.failure) { if (state.failure != null) haptics.failure() }

    val importPhase = backupImportSheetPhase(
        isImporting = state.isImporting,
        preview = state.preview,
        importResult = state.importResult,
        importCancelled = state.importCancelled,
        failure = state.failure,
    )
    val shouldShowImportOverlay = importPhase != BackupImportSheetPhase.NONE
    LaunchedEffect(shouldShowImportOverlay, overlayNavigator, workspace) {
        if (overlayNavigator != null && workspace != null) {
            if (shouldShowImportOverlay) {
                overlayNavigator.push(ShellOverlayRoute.BackupImport)
            } else {
                overlayNavigator.remove { it == ShellOverlayRoute.BackupImport }
            }
        }
    }
    if (state.exportSummary != null) {
        BackupExportSuccessOverlay(summary = state.exportSummary, onDismiss = { state.exportSummary = null })
        return
    }
    if (shouldShowImportOverlay && (overlayNavigator == null || workspace == null)) {
        BackupImportOverlay(
            state = rememberBackupImportOverlayState(state, importPhase, isRadioConnected),
            actions = rememberBackupImportOverlayActions(state, commitScope, onImportConfirmed),
        )
        return
    }

    Column(
        modifier.preferenceHubScroll(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BackupFileRows(
            state = BackupFileRowState(
                isExporting = state.isExporting,
                isBusy = isBusy,
                isParsing = state.isParsing,
                isRadioConnected = isRadioConnected,
                offersFileImport = onImportFile != null,
            ),
            actions = BackupFileRowActions(
                onExportClick = { state.showExportNotice = true },
                onBeginParse = { state.beginParse(onImportFile, commitScope) },
            ),
        )
        PreferenceHubFooter(
            stringResource(R.string.settings_backup_file_backup_footer),
        )
        PreferenceHubFooter(
            stringResource(R.string.settings_backup_file_backup_radio_config),
        )
        PreferenceHubFooter(
            stringResource(R.string.android_settings_backup_unencrypted_note),
        )
    }
    BackupExportConfirmDialog(
        visible = state.showExportNotice,
        isBusy = isBusy,
        onDismiss = { state.showExportNotice = false },
        onConfirm = {
            state.showExportNotice = false
            state.beginExport(commitScope, onExportConfirmed) { haptics.success() }
        },
    )
    BackupFailureDialog(
        failure = state.failure,
        preview = state.preview,
        onDismiss = { state.failure = null },
    )
}

data class BackupPreviewRow(val label: Int, val count: Int)

private class BackupManifestKind(
    @param:StringRes val label: Int,
    val preview: (BackupImportPreview) -> Int,
    val inserted: (BackupImportResult) -> Int,
    val skipped: (BackupImportResult) -> Int,
    val dropped: (BackupImportResult) -> Int,
)

private val backupManifest = listOf(
    BackupManifestKind(
        R.string.settings_backup_import_preview_messages,
        preview = { it.messageCount },
        inserted = { it.messagesInserted },
        skipped = { it.messagesSkipped },
        dropped = { it.messagesDropped },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_contacts,
        preview = { it.contactCount },
        inserted = { it.contactsInserted },
        skipped = { it.contactsSkipped },
        dropped = { _ -> 0 },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_channels,
        preview = { it.channelCount },
        inserted = { it.channelsInserted },
        skipped = { it.channelsSkipped },
        dropped = { it.channelsDropped },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_devices,
        preview = { it.deviceCount },
        inserted = { it.devicesInserted },
        skipped = { it.devicesSkipped },
        dropped = { _ -> 0 },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_room_messages,
        preview = { it.roomMessageCount },
        inserted = { it.roomMessagesInserted },
        skipped = { it.roomMessagesSkipped },
        dropped = { _ -> 0 },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_reactions,
        preview = { it.reactionCount },
        inserted = { it.reactionsInserted },
        skipped = { it.reactionsSkipped },
        dropped = { it.reactionsDropped },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_message_repeats,
        preview = { it.messageRepeatCount },
        inserted = { it.messageRepeatsInserted },
        skipped = { it.messageRepeatsSkipped },
        dropped = { _ -> 0 },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_saved_paths,
        preview = { it.savedTracePathCount },
        inserted = { it.savedTracePathsInserted },
        skipped = { it.savedTracePathsSkipped },
        dropped = { _ -> 0 },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_remote_node_sessions,
        preview = { it.roomMembershipCount + it.remoteAdminTargetCount },
        inserted = { it.roomMembershipsInserted + it.remoteAdminTargetsInserted },
        skipped = { it.roomMembershipsSkipped + it.remoteAdminTargetsSkipped },
        dropped = { _ -> 0 },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_blocked_senders,
        preview = { it.blockedChannelSenderCount },
        inserted = { it.blockedChannelSendersInserted },
        skipped = { it.blockedChannelSendersSkipped },
        dropped = { _ -> 0 },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_node_status_snapshots,
        preview = { it.nodeStatusSnapshotCount },
        inserted = { it.nodeStatusSnapshotsInserted },
        skipped = { it.nodeStatusSnapshotsSkipped },
        dropped = { _ -> 0 },
    ),
    BackupManifestKind(
        R.string.settings_backup_import_preview_discovered_nodes,
        preview = { it.discoveredNodeCount },
        inserted = { it.discoveredNodesInserted },
        skipped = { it.discoveredNodesSkipped },
        dropped = { it.discoveredNodesDropped },
    ),
)

private fun backupManifestRows(count: (BackupManifestKind) -> Int): List<BackupPreviewRow> = backupManifest.map {
    BackupPreviewRow(it.label, count(it))
}.filter { it.count > 0 }

fun backupPreviewRows(preview: BackupImportPreview): List<BackupPreviewRow> = backupManifestRows {
    it.preview(preview)
}

fun backupImportInsertedRows(result: BackupImportResult): List<BackupPreviewRow> = backupManifestRows {
    it.inserted(result)
}

fun backupImportAlreadyHereRows(result: BackupImportResult): List<BackupPreviewRow> = backupManifestRows {
    it.skipped(result)
}

fun backupImportDroppedRows(result: BackupImportResult): List<BackupPreviewRow> = backupManifestRows {
    it.dropped(result)
}

private val EXPORT_SUCCESS_HERO_SIZE = 44.dp
private val IMPORT_COUNT_SUMMARY_HORIZONTAL = 16.dp
private val IMPORT_COUNT_SUMMARY_VERTICAL = 12.dp

@Composable
internal fun BackupImportSheetBody(
    phase: BackupImportSheetPhase,
    preview: BackupImportPreview?,
    importResult: BackupImportResult?,
    failure: BackupFailure?,
    isCancellingImport: Boolean,
) {
    when (phase) {
        BackupImportSheetPhase.NONE -> Unit
        BackupImportSheetPhase.IMPORTING -> {
            AnnounceOnAppear(
                announce = true,
                message = stringResource(R.string.settings_backup_import_progress),
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
            ) {
                CircularProgressIndicator()
                if (isCancellingImport) {
                    Text(
                        text = stringResource(R.string.settings_backup_import_cancelling),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        BackupImportSheetPhase.SUCCESS -> importResult?.let { result ->
            ImportSuccessSection(result = result)
        }
        BackupImportSheetPhase.CANCELLED -> {
            AnnounceOnAppear(
                announce = true,
                message = stringResource(R.string.settings_backup_import_cancelled_title),
            )
            PreferenceHubCard {
                PreferenceHubStatusRow(
                    stringResource(R.string.settings_backup_import_cancelled_message),
                )
            }
        }
        BackupImportSheetPhase.FAILED -> failure?.takeIf { !it.isExport }?.let { f ->
            ImportFailedSection(failure = f)
        }
        BackupImportSheetPhase.PREVIEW -> preview?.let { p ->
            PreferenceHubSegmentedGroup(
                title = stringResource(R.string.settings_backup_import_preview_details),
            ) {
                row {
                    val exportDate = formatMessageDetailDateTime(
                        p.exportDateEpochSeconds,
                        formatter = LocalTimestampFormatter.current,
                    )
                    PreferenceHubValueRow(
                        label = stringResource(R.string.settings_backup_import_preview_exported),
                        value = exportDate,
                        besideLabel = true,
                    )
                }
                row {
                    PreferenceHubValueRow(
                        label = stringResource(R.string.settings_backup_import_preview_app_version),
                        value = "${p.appVersion} (${p.appBuild})",
                        besideLabel = true,
                    )
                }
                backupPreviewRows(p).forEach { entry ->
                    row {
                        PreferenceHubValueRow(
                            label = stringResource(entry.label),
                            value = entry.count.toString(),
                            besideLabel = true,
                        )
                    }
                }
            }
            PreferenceHubFooter(
                stringResource(R.string.settings_backup_import_preview_info),
            )
        }
    }
}

@Composable
private fun ImportFailedSection(failure: BackupFailure) {
    val title = stringResource(R.string.settings_backup_import_error_title)
    val message = backupErrorText(failure)
    AnnounceOnAppear(announce = true, message = title)
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            painter = painterResource(AppIcons.Error),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(EXPORT_SUCCESS_HERO_SIZE),
        )
        if (backupImportFailureShowsSeparateDetail(failure)) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ExportSuccessSection(summary: BackupExportSuccessSummary) {
    val announcement = stringResource(
        R.string.settings_backup_export_success_announcement,
        summary.filename,
    )
    AnnounceOnAppear(announce = true, message = announcement)
    Column(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            painter = painterResource(AppIcons.CheckCircle),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(EXPORT_SUCCESS_HERO_SIZE),
        )
        Text(
            text = summary.filename,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = formatBackupByteCount(summary.byteCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val rows = backupPreviewRows(summary.preview)
        if (rows.isNotEmpty()) {
            PreferenceHubSegmentedGroup(
                title = stringResource(R.string.settings_backup_export_success_included_section),
            ) {
                rows.forEach { entry ->
                    row { ImportCountRow(stringResource(entry.label), entry.count) }
                }
            }
        }
    }
}

@Composable
private fun ImportSuccessSection(result: BackupImportResult) {
    Column(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PreferenceHubCard {
            PreferenceHubStatusRow(importSuccessHeadline(result))
        }
        val inserted = backupImportInsertedRows(result)
        if (inserted.isNotEmpty()) {
            PreferenceHubSegmentedGroup(
                title = stringResource(R.string.settings_backup_import_success_added_section),
            ) {
                inserted.forEach { entry ->
                    row { ImportCountRow(stringResource(entry.label), entry.count) }
                }
            }
        }
        val alreadyHere = backupImportAlreadyHereRows(result)
        if (alreadyHere.isNotEmpty()) {
            ImportCountDisclosure(
                title = stringResource(R.string.settings_backup_import_success_already_here_section),
                summary = pluralStringResource(
                    R.plurals.settings_backup_import_success_already_here_summary,
                    result.totalSkipped,
                    result.totalSkipped,
                ),
                rows = alreadyHere,
            )
            PreferenceHubFooter(
                stringResource(R.string.settings_backup_import_success_already_here_footer),
            )
            if (result.totalMerged > 0) {
                PreferenceHubFooter(
                    pluralStringResource(
                        R.plurals.settings_backup_import_success_already_here_refreshed,
                        result.totalMerged,
                        result.totalMerged,
                    ),
                )
            }
        }
        if (result.totalDropped > 0) {
            ImportCountDisclosure(
                title = stringResource(R.string.settings_backup_import_success_dropped_section),
                summary = pluralStringResource(
                    R.plurals.settings_backup_import_success_dropped_summary,
                    result.totalDropped,
                    result.totalDropped,
                ),
                rows = backupImportDroppedRows(result),
            )
            val footer = droppedFooter(result)
            PreferenceHubFooter(
                formatTemplate(stringResource(footer.resource), footer.args),
            )
        }
    }
}

@Composable
private fun ImportCountDisclosure(title: String, summary: String, rows: List<BackupPreviewRow>) {
    var expanded by remember { mutableStateOf(false) }
    val description = stringResource(
        if (expanded) {
            R.string.android_chats_message_action_expanded
        } else {
            R.string.android_chats_message_action_collapsed
        },
    )
    PreferenceHubSegmentedGroup(title = title) {
        row {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) { stateDescription = description }
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(
                        horizontal = IMPORT_COUNT_SUMMARY_HORIZONTAL,
                        vertical = IMPORT_COUNT_SUMMARY_VERTICAL,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    painter = painterResource(if (expanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
                    contentDescription = null,
                )
            }
        }
        if (expanded) {
            rows.forEach { entry ->
                row { ImportCountRow(stringResource(entry.label), entry.count) }
            }
        }
    }
}

@Composable
private fun importSuccessHeadline(result: BackupImportResult): String = when {
    result.totalInserted > 0 -> pluralStringResource(
        R.plurals.settings_backup_import_success_subtitle_added,
        result.totalInserted,
        result.totalInserted,
    )
    result.totalMerged > 0 -> pluralStringResource(
        R.plurals.settings_backup_import_success_subtitle_refreshed,
        result.totalMerged,
        result.totalMerged,
    )
    else -> stringResource(R.string.settings_backup_import_nothing_to_import_subtitle)
}

@Composable
private fun ImportCountRow(label: String, count: Int) {
    if (count <= 0) return
    PreferenceHubValueRow(label = label, value = count.toString(), besideLabel = true)
}

private const val BYTES_PER_MEGABYTE = 1_048_576

internal fun backupErrorCopy(failure: BackupFailure): BackupErrorCopy = when (val error = failure.cause) {
    is AppBackupError.InvalidFile -> BackupErrorCopy(R.string.settings_backup_error_invalid_file)
    is AppBackupError.FileTooLarge -> BackupErrorCopy(
        R.string.settings_backup_error_file_too_large,
        listOf(error.actualBytes / BYTES_PER_MEGABYTE, error.maxBytes / BYTES_PER_MEGABYTE),
    )
    is AppBackupError.DecompressedTooLarge -> BackupErrorCopy(
        R.string.settings_backup_error_decompressed_too_large,
        listOf(error.maxBytes / BYTES_PER_MEGABYTE),
    )
    is AppBackupError.UnsupportedVersion -> BackupErrorCopy(
        R.string.settings_backup_error_unsupported_version,
        listOf(error.found, error.maxSupported),
    )
    is AppBackupError.CorruptedManifest -> BackupErrorCopy(R.string.settings_backup_error_corrupted_manifest)
    is AppBackupError.DiskFull -> BackupErrorCopy(R.string.settings_backup_error_disk_full)
    is AppBackupError.DeviceLocked -> BackupErrorCopy(R.string.settings_backup_error_device_locked)
    is AppBackupError.RadioErasePending -> BackupErrorCopy(R.string.settings_backup_error_radio_erase_pending)
    is AppBackupError.RadioConnected ->
        BackupErrorCopy(R.string.settings_backup_import_disabled_when_connected)
    else -> error.message?.takeIf { it.isNotBlank() }?.let { detail ->
        BackupErrorCopy(
            if (failure.isExport) {
                R.string.settings_backup_error_export_failed
            } else {
                R.string.settings_backup_error_import_failed
            },
            listOf(detail),
        )
    } ?: BackupErrorCopy(
        if (failure.isExport) {
            R.string.settings_backup_export_error_title
        } else {
            R.string.settings_backup_import_error_title
        },
    )
}

internal fun backupImportFailureShowsSeparateDetail(failure: BackupFailure): Boolean =
    backupErrorCopy(failure).resource != R.string.settings_backup_import_error_title

internal fun backupImportSheetPhase(
    isImporting: Boolean,
    preview: BackupImportPreview?,
    importResult: BackupImportResult?,
    importCancelled: Boolean,
    failure: BackupFailure?,
): BackupImportSheetPhase = when {
    isImporting -> BackupImportSheetPhase.IMPORTING
    importResult != null -> BackupImportSheetPhase.SUCCESS
    importCancelled -> BackupImportSheetPhase.CANCELLED
    failure != null && !failure.isExport && preview != null -> BackupImportSheetPhase.FAILED
    preview != null -> BackupImportSheetPhase.PREVIEW
    else -> BackupImportSheetPhase.NONE
}

internal fun backupImportOverlayTitleRes(
    phase: BackupImportSheetPhase,
    importResult: BackupImportResult? = null,
    isCancellingImport: Boolean = false,
) = when (phase) {
    BackupImportSheetPhase.IMPORTING -> if (isCancellingImport) {
        R.string.settings_backup_import_cancelling
    } else {
        R.string.settings_backup_import_progress
    }
    BackupImportSheetPhase.SUCCESS -> if (importResult?.hasRestoredChanges == false) {
        R.string.settings_backup_import_nothing_to_import_title
    } else {
        R.string.settings_backup_import_success_title
    }
    BackupImportSheetPhase.CANCELLED -> R.string.settings_backup_import_cancelled_title
    BackupImportSheetPhase.FAILED -> R.string.settings_backup_import_error_title
    BackupImportSheetPhase.PREVIEW, BackupImportSheetPhase.NONE ->
        R.string.settings_backup_import_preview_title
}

internal fun backupFailureForDialog(failure: BackupFailure?, preview: BackupImportPreview?): BackupFailure? =
    failure?.takeIf { it.isExport || preview == null }

private const val BACKUP_PROGRESS_SIZE = 20

@Immutable
internal data class BackupImportOverlayState(
    val phase: BackupImportSheetPhase,
    val preview: BackupImportPreview?,
    val importResult: BackupImportResult?,
    val failure: BackupFailure?,
    val isCancellingImport: Boolean,
    val isExporting: Boolean,
    val isParsing: Boolean,
    val isRadioConnected: Boolean,
    val stagedBackup: StagedBackup?,
)

internal data class BackupImportOverlayActions(
    val onDismiss: () -> Unit,
    val onSkip: () -> Unit,
    val onStart: () -> Boolean,
    val onImported: (BackupImportResult?) -> Unit,
    val onCancelled: () -> Unit,
    val onFailed: (Exception) -> Unit,
    val onFinished: () -> Unit,
    val onJob: (Job) -> Unit,
    val onCancel: () -> Unit,
    val commitScope: CoroutineScope,
    val onImportConfirmed: suspend (StagedBackup) -> BackupImportResult?,
)

internal data class BackupFileRowState(
    val isExporting: Boolean,
    val isBusy: Boolean,
    val isParsing: Boolean,
    val isRadioConnected: Boolean,
    val offersFileImport: Boolean,
)

internal data class BackupFileRowActions(val onExportClick: () -> Unit, val onBeginParse: () -> Unit)

@Composable
internal fun backupErrorText(failure: BackupFailure): String {
    val copy = backupErrorCopy(failure)
    return formatTemplate(stringResource(copy.resource), copy.args)
}

@Composable
internal fun BackupExportSuccessOverlay(summary: BackupExportSuccessSummary?, onDismiss: () -> Unit) {
    val ready = summary ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_backup_export_success_title)) },
        text = { ExportSuccessSection(summary = ready) },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.localizable_common_ok))
            }
        },
    )
}

@Composable
internal fun BackupImportOverlay(state: BackupImportOverlayState, actions: BackupImportOverlayActions) {
    if (state.phase == BackupImportSheetPhase.NONE) return
    val upEnabled = !state.isCancellingImport
    ShellCoverDialog(
        onDismiss = { if (upEnabled) actions.onDismiss() },
        title = stringResource(
            backupImportOverlayTitleRes(state.phase, state.importResult, state.isCancellingImport),
        ),
        dismissEnabled = upEnabled,
    ) { innerPadding ->
        Column(Modifier.preferenceHubInset(innerPadding)) {
            Column(preferenceHubFormScroll()) {
                BackupImportSheetBody(
                    phase = state.phase,
                    preview = state.preview,
                    importResult = state.importResult,
                    failure = state.failure,
                    isCancellingImport = state.isCancellingImport,
                )
            }
            BackupImportPhaseActions(state = state, actions = actions)
        }
    }
}

@Composable
fun BackupImportOverlayHost(onDismiss: () -> Unit) {
    val viewModel: BackupSettingsScreenViewModel = metroViewModel()
    val workspace = viewModel.workspace
    if (workspace == null) {
        LaunchedEffect(Unit) { onDismiss() }
        ShellCoverScaffold(onDismiss = onDismiss, title = "") { _ -> }
        return
    }
    val deviceState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isRadioConnected = deviceState.isRadioLinked
    val state = workspace.state
    val importPhase = backupImportSheetPhase(
        isImporting = state.isImporting,
        preview = state.preview,
        importResult = state.importResult,
        importCancelled = state.importCancelled,
        failure = state.failure,
    )
    val upEnabled = !state.isCancellingImport
    val backLock = LocalOverlayBackLock.current
    LaunchedEffect(backLock, upEnabled) {
        backLock?.invoke(!upEnabled)
    }
    DisposableEffect(backLock) {
        onDispose { backLock?.invoke(false) }
    }
    val overlayState = rememberBackupImportOverlayState(state, importPhase, isRadioConnected)
    val actions = rememberBackupImportOverlayActions(
        state = state,
        commitScope = workspace.scope,
        onImportConfirmed = viewModel::importBackup,
        onDismissOverride = {
            state.dismissImportSheet()
            onDismiss()
        },
    )
    ShellCoverScaffold(
        onDismiss = { if (upEnabled) actions.onDismiss() },
        title = stringResource(
            backupImportOverlayTitleRes(overlayState.phase, overlayState.importResult, overlayState.isCancellingImport),
        ),
        dismissEnabled = upEnabled,
        installBackHandler = false,
    ) { innerPadding ->
        Column(Modifier.preferenceHubInset(innerPadding)) {
            Column(preferenceHubFormScroll()) {
                BackupImportSheetBody(
                    phase = overlayState.phase,
                    preview = overlayState.preview,
                    importResult = overlayState.importResult,
                    failure = overlayState.failure,
                    isCancellingImport = overlayState.isCancellingImport,
                )
            }
            BackupImportPhaseActions(state = overlayState, actions = actions)
        }
    }
}

internal fun rememberBackupImportOverlayState(
    state: BackupSettingsState,
    importPhase: BackupImportSheetPhase,
    isRadioConnected: Boolean,
): BackupImportOverlayState = BackupImportOverlayState(
    phase = importPhase,
    preview = state.preview,
    importResult = state.importResult,
    failure = state.failure,
    isCancellingImport = state.isCancellingImport,
    isExporting = state.isExporting,
    isParsing = state.isParsing,
    isRadioConnected = isRadioConnected,
    stagedBackup = state.stagedBackup,
)

internal fun rememberBackupImportOverlayActions(
    state: BackupSettingsState,
    commitScope: CoroutineScope,
    onImportConfirmed: suspend (StagedBackup) -> BackupImportResult?,
    onDismissOverride: () -> Unit = { state.dismissImportSheet() },
): BackupImportOverlayActions = BackupImportOverlayActions(
    onDismiss = onDismissOverride,
    onSkip = { state.clearImportOverlay() },
    onStart = {
        if (state.isImporting) {
            false
        } else {
            state.isImporting = true
            state.isCancellingImport = false
            state.importCancelled = false
            true
        }
    },
    onImported = { result ->
        state.stagedBackup?.cancel()
        state.preview = null
        state.stagedBackup = null
        state.importResult = result
    },
    onCancelled = {
        state.stagedBackup?.cancel()
        state.preview = null
        state.stagedBackup = null
        state.importCancelled = true
    },
    onFailed = { error -> state.failure = BackupFailure(error) },
    onFinished = {
        state.isImporting = false
        state.isCancellingImport = false
        state.importJob = null
    },
    onJob = { job -> state.importJob = job },
    onCancel = { state.cancelImport() },
    commitScope = commitScope,
    onImportConfirmed = onImportConfirmed,
)

@Composable
private fun BackupImportPhaseActions(state: BackupImportOverlayState, actions: BackupImportOverlayActions) {
    val actionModifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding)
    when (state.phase) {
        BackupImportSheetPhase.PREVIEW -> {
            val previewForCommit = state.preview
            if (previewForCommit != null) {
                Button(
                    onClick = { launchBackupImport(previewForCommit, state, actions) },
                    enabled = canCommitBackupImport(previewForCommit.manifestValid, state.isRadioConnected) &&
                        !state.isExporting &&
                        !state.isParsing,
                    modifier = actionModifier,
                ) {
                    Text(stringResource(R.string.settings_backup_import_preview_button))
                }
            }
        }
        BackupImportSheetPhase.IMPORTING -> {
            OutlinedButton(
                onClick = { if (!state.isCancellingImport) actions.onCancel() },
                enabled = !state.isCancellingImport,
                modifier = actionModifier,
            ) {
                Text(stringResource(R.string.settings_backup_import_preview_cancel))
            }
        }
        BackupImportSheetPhase.SUCCESS, BackupImportSheetPhase.CANCELLED -> {
            Button(
                onClick = actions.onDismiss,
                modifier = actionModifier,
            ) {
                Text(stringResource(R.string.localizable_common_ok))
            }
        }
        BackupImportSheetPhase.FAILED -> {
            Button(
                onClick = actions.onDismiss,
                modifier = actionModifier,
            ) {
                Text(stringResource(R.string.settings_backup_import_error_dismiss))
            }
        }
        BackupImportSheetPhase.NONE -> Unit
    }
}

@Suppress("TooGenericExceptionCaught")
internal fun launchBackupImport(
    preview: BackupImportPreview,
    state: BackupImportOverlayState,
    actions: BackupImportOverlayActions,
) {
    val staged = state.stagedBackup
    if (staged == null || !canCommitBackupImport(preview.manifestValid, state.isRadioConnected)) {
        actions.onSkip()
        return
    }
    if (!actions.onStart()) return
    val job = actions.commitScope.launch {
        try {
            val result = actions.onImportConfirmed(staged)
            actions.onImported(result)
        } catch (cancelled: CancellationException) {
            actions.onCancelled()
            throw cancelled
        } catch (error: Exception) {
            actions.onFailed(error)
        } finally {
            actions.onFinished()
        }
    }
    actions.onJob(job)
}

@Composable
internal fun BackupFileRows(state: BackupFileRowState, actions: BackupFileRowActions) {
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.settings_backup_file_backup_header),
    ) {
        row {
            if (state.isExporting) {
                ListItem(
                    trailingContent = {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(BACKUP_PROGRESS_SIZE.dp)
                                .alpha(DISABLED_CONTENT_ALPHA),
                            strokeWidth = 2.dp,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                ) {
                    enabledContentHeadline(
                        text = stringResource(R.string.settings_backup_export_progress),
                        enabled = false,
                    )
                }
            } else {
                val exportEnabled = !state.isBusy
                ListItem(
                    supportingContent = {
                        Text(
                            text = stringResource(R.string.settings_backup_export_subtitle),
                            color = gatedContentColor(exportEnabled, MaterialTheme.colorScheme.onSurfaceVariant),
                        )
                    },
                    leadingContent = {
                        Icon(
                            painter = painterResource(AppIcons.Share),
                            contentDescription = null,
                            tint = gatedContentColor(exportEnabled, LocalContentColor.current),
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = exportEnabled) { actions.onExportClick() },
                ) {
                    enabledContentHeadline(
                        text = stringResource(R.string.settings_backup_export_title),
                        enabled = exportEnabled,
                    )
                }
            }
        }
        if (state.offersFileImport) {
            row {
                val importEnabled = !state.isRadioConnected && !state.isBusy
                ListItem(
                    supportingContent = {
                        Text(
                            text = if (state.isRadioConnected) {
                                stringResource(R.string.settings_backup_import_disabled_when_connected)
                            } else {
                                stringResource(R.string.settings_backup_import_subtitle)
                            },
                            color = gatedContentColor(importEnabled, MaterialTheme.colorScheme.onSurfaceVariant),
                        )
                    },
                    leadingContent = {
                        Icon(
                            painter = painterResource(AppIcons.CloudDownload),
                            contentDescription = null,
                            tint = gatedContentColor(importEnabled, LocalContentColor.current),
                        )
                    },
                    trailingContent = if (state.isParsing) {
                        {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .size(BACKUP_PROGRESS_SIZE.dp)
                                    .alpha(DISABLED_CONTENT_ALPHA),
                                strokeWidth = 2.dp,
                            )
                        }
                    } else {
                        null
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = importEnabled) { actions.onBeginParse() },
                ) {
                    enabledContentHeadline(
                        text = if (state.isParsing) {
                            stringResource(R.string.settings_backup_import_parsing)
                        } else {
                            stringResource(R.string.settings_backup_import_title)
                        },
                        enabled = importEnabled,
                    )
                }
            }
        }
    }
}

@Composable
internal fun BackupExportConfirmDialog(
    visible: Boolean,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (!visible) return
    ConfirmAlertDialog(
        title = stringResource(R.string.settings_backup_export_alert_title),
        message = stringResource(R.string.settings_backup_export_alert_message),
        confirmLabel = stringResource(R.string.settings_backup_export_alert_export),
        dismissLabel = stringResource(R.string.settings_backup_export_alert_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmEnabled = !isBusy,
    )
}

@Composable
internal fun BackupFailureDialog(failure: BackupFailure?, preview: BackupImportPreview?, onDismiss: () -> Unit) {
    val shown = backupFailureForDialog(failure, preview) ?: return
    ThreadErrorDialog(message = backupErrorText(shown), onDismiss = onDismiss)
}
