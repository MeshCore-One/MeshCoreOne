package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.runReportingException
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.ui.ButtonIconLabel
import one.meshcore.ui.ButtonProgressIndicator
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubScroll

@Composable
fun DiagnosticsSettingsScreen(
    onExportLogs: suspend () -> String = { "" },
    onClearLogs: suspend () -> Unit = {},
    onShareExport: (String) -> Unit = {},
    collectionEnabled: Boolean = false,
    hasPendingCrashLogs: suspend () -> Boolean = { false },
    onEnableCollection: suspend () -> Boolean = { false },
    onDisableCollection: suspend () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(modifier.preferenceHubScroll()) {
        DiagnosticsLogSection(
            onExportLogs = onExportLogs,
            onClearLogs = onClearLogs,
            onShareExport = onShareExport,
            collectionEnabled = collectionEnabled,
            hasPendingCrashLogs = hasPendingCrashLogs,
            onEnableCollection = onEnableCollection,
            onDisableCollection = onDisableCollection,
            showHeader = false,
        )
    }
}

@Composable
internal fun DiagnosticsLogSection(
    onExportLogs: suspend () -> String,
    onClearLogs: suspend () -> Unit,
    onShareExport: (String) -> Unit,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    collectionEnabled: Boolean = false,
    hasPendingCrashLogs: suspend () -> Boolean = { false },
    onEnableCollection: suspend () -> Boolean = { false },
    onDisableCollection: suspend () -> Unit = {},
) {
    var showClear by remember { mutableStateOf(false) }
    var showDisable by remember { mutableStateOf(false) }
    var collectLogs by remember { mutableStateOf(collectionEnabled) }
    var crashLogsAvailable by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isExporting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val exportFailed = stringResource(R.string.settings_diagnostics_error_export_failed)
    val settingsErrorText = rememberSettingsErrorText()

    LaunchedEffect(hasPendingCrashLogs, collectLogs) {
        crashLogsAvailable = runReportingException({ false }) { hasPendingCrashLogs() }
    }

    Column(modifier.fillMaxWidth()) {
        PreferenceHubCard(
            title = if (showHeader) {
                stringResource(R.string.settings_diagnostics_header)
            } else {
                null
            },
        ) {
            SettingsToggleRow(
                label = stringResource(R.string.settings_diagnostics_collect_logs),
                checked = collectLogs,
                onCheckedChange = { turnOn ->
                    when (diagnosticsCollectionToggle(turnOn)) {
                        DiagnosticsCollectionToggle.EnableNow -> {
                            scope.launch {
                                onEnableCollection()
                                collectLogs = DebugLogBuffer.isCollectionEnabled()
                            }
                        }
                        DiagnosticsCollectionToggle.ConfirmDisable -> showDisable = true
                    }
                },
                leadingIcon = AppIcons.BugReport,
            )
            if (collectLogs || crashLogsAvailable) {
                Column(
                    modifier = Modifier.padding(PreferenceHubCardPadding),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    DiagnosticsExportButton(
                        isExporting = isExporting,
                        enabled = !isExporting,
                        onClick = {
                            if (!isExporting) {
                                isExporting = true
                                scope.launch {
                                    try {
                                        val result = runDiagnosticsLogOperation { onExportLogs() }
                                        val exportError = diagnosticsExportErrorMessage(result, exportFailed)
                                        if (exportError != null) {
                                            errorMessage = exportError
                                        } else {
                                            errorMessage = null
                                            onShareExport(result.getOrThrow())
                                        }
                                    } finally {
                                        isExporting = false
                                    }
                                }
                            }
                        },
                    )
                    OutlinedButton(onClick = { showClear = true }, modifier = Modifier.fillMaxWidth()) {
                        ButtonIconLabel(
                            title = stringResource(R.string.settings_diagnostics_clear_logs),
                            icon = AppIcons.Delete,
                        )
                    }
                }
            }
        }
        PreferenceHubFooter(
            stringResource(
                if (collectLogs || crashLogsAvailable) {
                    R.string.settings_diagnostics_footer
                } else {
                    R.string.settings_diagnostics_footer_disabled
                },
            ),
        )
    }

    if (showClear) {
        ConfirmAlertDialog(
            title = stringResource(R.string.settings_diagnostics_alert_clear_title),
            message = stringResource(R.string.settings_diagnostics_alert_clear_message),
            confirmLabel = stringResource(R.string.settings_diagnostics_alert_clear_confirm),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                showClear = false
                scope.launch {
                    runDiagnosticsLogOperation { onClearLogs() }
                        .onSuccess { crashLogsAvailable = false }
                        .onFailure { errorMessage = settingsErrorText(it) }
                }
            },
            onDismiss = { showClear = false },
        )
    }
    if (showDisable) {
        ConfirmAlertDialog(
            title = stringResource(R.string.settings_diagnostics_alert_disable_title),
            message = stringResource(R.string.settings_diagnostics_alert_disable_message),
            confirmLabel = stringResource(R.string.settings_diagnostics_alert_disable_confirm),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                showDisable = false
                scope.launch {
                    try {
                        runReportingException({ failure ->
                            collectLogs = DebugLogBuffer.isCollectionEnabled()
                            errorMessage = settingsErrorText(failure)
                        }) {
                            onDisableCollection()
                            collectLogs = DebugLogBuffer.isCollectionEnabled()
                        }
                    } catch (cancelled: CancellationException) {
                        collectLogs = DebugLogBuffer.isCollectionEnabled()
                        throw cancelled
                    }
                }
            },
            onDismiss = { showDisable = false },
        )
    }
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = { errorMessage = null })
    }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun <T> runDiagnosticsLogOperation(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}

internal fun diagnosticsExportErrorMessage(result: Result<String>, exportFailed: String): String? {
    val text = result.getOrNull()
    return if (result.isFailure || text.isNullOrBlank()) exportFailed else null
}

internal enum class DiagnosticsCollectionToggle {
    EnableNow,
    ConfirmDisable,
}

internal fun diagnosticsCollectionToggle(turnOn: Boolean): DiagnosticsCollectionToggle =
    if (turnOn) DiagnosticsCollectionToggle.EnableNow else DiagnosticsCollectionToggle.ConfirmDisable

@Composable
internal fun DiagnosticsExportButton(isExporting: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (isExporting) {
            ButtonProgressIndicator()
        } else {
            Icon(
                painter = painterResource(AppIcons.Share),
                contentDescription = null,
                modifier = Modifier.size(ButtonDefaults.IconSize),
            )
        }
        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
        Text(stringResource(R.string.settings_diagnostics_export_logs))
    }
}
