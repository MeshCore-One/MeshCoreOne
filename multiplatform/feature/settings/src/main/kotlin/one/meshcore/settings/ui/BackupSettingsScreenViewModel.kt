package one.meshcore.settings.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import one.meshcore.backup.BackupExportSuccessSummary
import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.SavedBackupDocument
import one.meshcore.backup.StagedBackup
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.MAX_DISCOVERED_NODES_PER_RADIO
import one.meshcore.core.resources.R
import one.meshcore.session.DefaultBackupCoordinator

@ContributesIntoMap(AppScope::class)
@ViewModelKey
class BackupSettingsScreenViewModel internal constructor(
    initialConnectionState: RadioConnectionState = RadioConnectionState.Disconnected.Idle,
    connectionStateUpdates: Flow<RadioConnectionState> = MutableStateFlow(initialConnectionState),
    private val exportBackupFn: suspend (
        saveDocument: suspend (suspend (String) -> Unit) -> SavedBackupDocument?,
    ) -> BackupExportSuccessSummary? = { null },
    private val importBackupFn: suspend (StagedBackup) -> BackupImportResult? = { null },
    val workspace: BackupSettingsWorkspace? = null,
) : ViewModel() {
    @Inject
    constructor(
        activeSession: ActiveSessionProvider,
        backupCoordinator: DefaultBackupCoordinator,
        workspace: BackupSettingsWorkspace,
    ) : this(
        initialConnectionState = activeSession.connectionState.value,
        connectionStateUpdates = activeSession.connectionState,
        exportBackupFn = backupCoordinator::exportBackup,
        importBackupFn = backupCoordinator::importStagedBackup,
        workspace = workspace,
    )

    val connectionState: StateFlow<RadioConnectionState> = connectionStateUpdates
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), initialConnectionState)

    suspend fun exportBackup(
        saveDocument: suspend (suspend (String) -> Unit) -> SavedBackupDocument?,
    ): BackupExportSuccessSummary? = exportBackupFn(saveDocument)

    suspend fun importBackup(staged: StagedBackup): BackupImportResult? = importBackupFn(staged)
}

internal class BackupSettingsState {
    var showExportNotice by mutableStateOf(false)
    var stagedBackup by mutableStateOf<StagedBackup?>(null)
    var preview by mutableStateOf<BackupImportPreview?>(null)
    var failure by mutableStateOf<BackupFailure?>(null)
    var isExporting by mutableStateOf(false)
    var isParsing by mutableStateOf(false)
    var importResult by mutableStateOf<BackupImportResult?>(null)
    var exportSummary by mutableStateOf<BackupExportSuccessSummary?>(null)
    var importJob by mutableStateOf<Job?>(null)
    var isImporting by mutableStateOf(false)
    var isCancellingImport by mutableStateOf(false)
    var importCancelled by mutableStateOf(false)

    val isBusy: Boolean get() = isExporting || isImporting || isParsing
}

internal fun BackupSettingsState.clearImportOverlay() {
    stagedBackup?.cancel()
    preview = null
    importResult = null
    importCancelled = false
    stagedBackup = null
    if (failure?.isExport == false) failure = null
}

internal fun BackupSettingsState.dismissImportSheet() {
    if (isImporting) {
        if (!isCancellingImport) cancelImport()
        return
    }
    clearImportOverlay()
}

@Suppress("TooGenericExceptionCaught")
internal fun BackupSettingsState.beginExport(
    scope: CoroutineScope,
    onExportConfirmed: suspend () -> BackupExportSuccessSummary?,
    onExported: () -> Unit,
) {
    if (isBusy) return
    isExporting = true
    scope.launch {
        try {
            val summary = onExportConfirmed()
            if (summary != null) {
                exportSummary = summary
                onExported()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = BackupFailure(error, isExport = true)
        } finally {
            isExporting = false
        }
    }
}

@Suppress("TooGenericExceptionCaught")
internal fun BackupSettingsState.beginParse(pick: (suspend () -> StagedBackup?)?, scope: CoroutineScope) {
    if (isBusy) return
    val choose = pick ?: return
    stagedBackup?.cancel()
    stagedBackup = null
    failure = null
    preview = null
    isParsing = true
    scope.launch {
        try {
            val staged = choose.invoke()
            if (staged != null) {
                stagedBackup = staged
                preview = staged.preview
                importResult = null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = BackupFailure(error)
            preview = null
        } finally {
            isParsing = false
        }
    }
}

internal fun BackupSettingsState.cancelImport() {
    isCancellingImport = true
    importJob?.cancel()
}

internal fun backupImportRestored(result: BackupImportResult?): Boolean = result?.hasRestoredChanges == true

@Immutable
data class ImportDroppedFooter(val resource: Int, val args: List<Any>)

fun droppedFooter(result: BackupImportResult): ImportDroppedFooter = when {
    result.channelsDropped > 0 && result.discoveredNodesDropped > 0 ->
        ImportDroppedFooter(R.string.settings_backup_import_success_dropped_footer_mixed, discoverCap)
    result.discoveredNodesDropped > 0 ->
        ImportDroppedFooter(R.string.settings_backup_import_success_dropped_footer_discovered_nodes, discoverCap)
    else -> ImportDroppedFooter(R.string.settings_backup_import_success_dropped_footer, emptyList())
}

private val discoverCap = listOf(MAX_DISCOVERED_NODES_PER_RADIO)
