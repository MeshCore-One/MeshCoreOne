package one.meshcore.settings.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.connection.TransportType
import one.meshcore.contact.StaleNodeRemovalResult
import one.meshcore.core.resources.R
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.ButtonIconLabel
import one.meshcore.ui.ButtonProgressIndicator
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.radioConnectionHint

@Composable
fun DangerZoneSettingsScreen(
    isDeviceConnected: Boolean,
    transportType: TransportType? = null,
    canDropOsBond: Boolean = false,
    onForgetKeepData: suspend () -> Unit = {},
    onForgetDeleteData: suspend () -> Unit = {},
    onFactoryReset: suspend () -> Boolean = { true },
    onLeaveAfterDestructive: () -> Unit = {},
    unfavoritedCount: suspend () -> Int = { 0 },
    onRemoveUnfavorited: suspend () -> StaleNodeRemovalResult = {
        StaleNodeRemovalResult(removed = 0, total = 0)
    },
    commitScope: CoroutineScope? = null,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    var showForget by remember { mutableStateOf(false) }
    var showReset by remember { mutableStateOf(false) }
    var pendingRemoveCount by remember { mutableStateOf<Int?>(null) }
    var resultMessage by remember { mutableStateOf<String?>(null) }
    var partialRemoval by remember { mutableStateOf<StaleNodeRemovalResult?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var removePhase by remember { mutableStateOf(DangerZoneRemoveLabel.Idle) }
    var isResetting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val effectiveCommitScope = commitScope ?: scope
    val currentOnLeave by rememberUpdatedState(onLeaveAfterDestructive)
    val settingsErrorText = rememberSettingsErrorText()
    val noneFound = stringResource(R.string.settings_danger_zone_alert_remove_unfavorited_none_found)
    val servicesUnavailable = stringResource(R.string.settings_danger_zone_error_services_unavailable)

    val removeEnabled = isDeviceConnected && removePhase == DangerZoneRemoveLabel.Idle
    val removeLabel = removePhase
    Column(
        modifier
            .fillMaxWidth()
            .then(if (embedded) Modifier else Modifier.preferenceHubScroll()),
    ) {
        PreferenceHubCard(
            title = if (embedded) stringResource(R.string.settings_danger_zone_header) else null,
        ) {
            Column(
                modifier = Modifier.padding(PreferenceHubCardPadding),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        if (!removeEnabled) return@OutlinedButton
                        scope.launch {
                            runDangerZoneCommand(
                                onFailure = { errorMessage = settingsErrorText(it) },
                                setBusy = { busy ->
                                    removePhase = if (busy) {
                                        DangerZoneRemoveLabel.Counting
                                    } else {
                                        DangerZoneRemoveLabel.Idle
                                    }
                                },
                            ) {
                                val count = unfavoritedCount()
                                if (count == 0) resultMessage = noneFound else pendingRemoveCount = count
                            }
                        }
                    },
                    enabled = removeEnabled,
                    colors = if (removeLabel == DangerZoneRemoveLabel.Success) {
                        ButtonDefaults.outlinedButtonColors(
                            disabledContentColor = MaterialTheme.colorScheme.primary.copy(
                                alpha = DISABLED_CONTENT_ALPHA,
                            ),
                        )
                    } else {
                        ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    },
                    modifier = Modifier.fillMaxWidth().radioConnectionHint(isDeviceConnected),
                ) {
                    DangerZoneRemoveButtonContent(label = removeLabel)
                }
                OutlinedButton(
                    onClick = { showForget = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ButtonIconLabel(
                        title = stringResource(R.string.settings_danger_zone_forget_device),
                        icon = AppIcons.Delete,
                    )
                }
                OutlinedButton(
                    onClick = { showReset = true },
                    enabled = isDeviceConnected && !isResetting,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth().radioConnectionHint(isDeviceConnected),
                ) {
                    DangerZoneResetButtonContent(isResetting = isResetting)
                }
            }
        }
        PreferenceHubFooter(
            text = stringResource(R.string.settings_danger_zone_footer),
        )
    }

    if (showForget) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showForget = false },
            title = { Text(stringResource(R.string.settings_danger_zone_dialog_forget_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap)) {
                    Text(stringResource(R.string.settings_danger_zone_dialog_forget_message))
                    Button(
                        onClick = {
                            showForget = false
                            effectiveCommitScope.launch {
                                runDangerZoneCommand({ errorMessage = settingsErrorText(it) }) {
                                    onForgetKeepData()
                                    currentOnLeave()
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.settings_danger_zone_dialog_forget_keep_data))
                    }
                    OutlinedButton(
                        onClick = {
                            showForget = false
                            effectiveCommitScope.launch {
                                runDangerZoneCommand({ errorMessage = settingsErrorText(it) }) {
                                    onForgetDeleteData()
                                    currentOnLeave()
                                }
                            }
                        },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.settings_danger_zone_dialog_forget_delete_all))
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showForget = false }) {
                    Text(stringResource(R.string.settings_backup_import_preview_cancel))
                }
            },
        )
    }
    if (showReset) {
        ConfirmAlertDialog(
            title = stringResource(R.string.settings_danger_zone_alert_reset_title),
            message = stringResource(dangerZoneResetMessageResource(transportType, canDropOsBond)),
            confirmLabel = stringResource(R.string.settings_danger_zone_alert_reset_confirm),
            dismissLabel = stringResource(R.string.settings_backup_import_preview_cancel),
            onConfirm = {
                showReset = false
                effectiveCommitScope.launch {
                    runDangerZoneCommand({ errorMessage = settingsErrorText(it) }, { isResetting = it }) {
                        if (onFactoryReset()) currentOnLeave() else errorMessage = servicesUnavailable
                    }
                }
            },
            onDismiss = { showReset = false },
            confirmButtonColors = ButtonDefaults.textButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
            ),
        )
    }
    pendingRemoveCount?.let { count ->
        ConfirmAlertDialog(
            title = stringResource(R.string.settings_danger_zone_alert_remove_unfavorited_title),
            message = pluralStringResource(
                R.plurals.settings_danger_zone_alert_remove_unfavorited_message,
                count,
                count,
            ),
            confirmLabel = stringResource(R.string.settings_danger_zone_alert_remove_unfavorited_confirm),
            dismissLabel = stringResource(R.string.settings_backup_import_preview_cancel),
            onConfirm = {
                pendingRemoveCount = null
                removePhase = DangerZoneRemoveLabel.Removing
                effectiveCommitScope.launch {
                    var succeeded = false
                    runDangerZoneCommand(
                        onFailure = { errorMessage = settingsErrorText(it) },
                        setBusy = { busy ->
                            if (!busy && !succeeded) removePhase = DangerZoneRemoveLabel.Idle
                        },
                    ) {
                        val result = onRemoveUnfavorited()
                        if (result.removed == result.total) {
                            succeeded = true
                            removePhase = DangerZoneRemoveLabel.Success
                        } else {
                            partialRemoval = result
                        }
                    }
                    if (succeeded) {
                        delay(REMOVE_SUCCESS_DISPLAY_MS)
                        removePhase = DangerZoneRemoveLabel.Idle
                    }
                }
            },
            onDismiss = { pendingRemoveCount = null },
        )
    }
    resultMessage?.let { message ->
        AcknowledgedAlertDialog(
            title = stringResource(R.string.settings_danger_zone_alert_remove_unfavorited_result_title),
            message = message,
            confirmLabel = stringResource(R.string.localizable_common_ok),
            onDismiss = { resultMessage = null },
        )
    }
    partialRemoval?.let { result ->
        AcknowledgedAlertDialog(
            title = stringResource(R.string.settings_danger_zone_alert_remove_unfavorited_result_title),
            message = pluralStringResource(
                R.plurals.settings_danger_zone_alert_remove_unfavorited_partial,
                result.total,
                result.removed,
                result.total,
            ),
            confirmLabel = stringResource(R.string.localizable_common_ok),
            onDismiss = { partialRemoval = null },
        )
    }
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = { errorMessage = null })
    }
}

@Composable
private fun DangerZoneResetButtonContent(isResetting: Boolean) {
    if (isResetting) {
        FilledButtonProgress()
        Text(stringResource(R.string.settings_danger_zone_resetting))
    } else {
        ButtonIconLabel(
            title = stringResource(R.string.settings_danger_zone_factory_reset),
            icon = AppIcons.Warning,
        )
    }
}

@Composable
private fun DangerZoneRemoveButtonContent(label: DangerZoneRemoveLabel) {
    when (label) {
        DangerZoneRemoveLabel.Counting -> ButtonProgressIndicator()
        DangerZoneRemoveLabel.Removing ->
            Text(stringResource(R.string.settings_danger_zone_removing))
        DangerZoneRemoveLabel.Success -> {
            Icon(
                painter = painterResource(AppIcons.CheckCircle),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(ButtonDefaults.IconSize).alpha(DISABLED_CONTENT_ALPHA),
            )
            Spacer(Modifier.size(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.settings_danger_zone_removed))
        }
        DangerZoneRemoveLabel.Idle -> ButtonIconLabel(
            title = stringResource(R.string.settings_danger_zone_remove_unfavorited),
            icon = AppIcons.GroupOff,
        )
    }
}

private const val REMOVE_SUCCESS_DISPLAY_MS = 1_500L

@StringRes
internal fun dangerZoneResetMessageResource(transportType: TransportType?, canDropOsBond: Boolean): Int =
    if (transportType == TransportType.BLUETOOTH && !canDropOsBond) {
        R.string.android_settings_danger_zone_alert_reset_message_ble_settings
    } else {
        R.string.android_settings_danger_zone_alert_reset_message
    }

private enum class DangerZoneRemoveLabel {
    Counting,
    Removing,
    Success,
    Idle,
}

@Suppress("TooGenericExceptionCaught")
private suspend fun runDangerZoneCommand(
    onFailure: (Throwable) -> Unit,
    setBusy: (Boolean) -> Unit = {},
    command: suspend () -> Unit,
) {
    setBusy(true)
    try {
        command()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        onFailure(error)
    } finally {
        setBusy(false)
    }
}
