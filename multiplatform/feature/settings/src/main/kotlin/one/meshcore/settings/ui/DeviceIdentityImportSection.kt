package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.core.resources.R
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.settings.isPrivateKeyHexLength
import one.meshcore.settings.parsePrivateKeyHex
import one.meshcore.settings.sanitizePrivateKeyHexInput
import one.meshcore.ui.AppHaptics
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding

@Composable
internal fun ImportPrivateKeySection(
    busy: Boolean,
    rejectedMessage: String,
    featureDisabledMessage: String,
    invalidHexMessage: String,
    invalidKeyMessage: String,
    sessionText: (Throwable) -> String,
    onBusyChange: (Boolean) -> Unit,
    onError: (String?) -> Unit,
    onImportPrivateKey: suspend (ByteArray) -> Unit,
    onSuccess: () -> Unit = {},
    haptics: AppHaptics,
    scope: CoroutineScope,
    importing: Boolean = false,
) {
    var importHex by remember { mutableStateOf("") }
    var pendingKey by remember { mutableStateOf<ByteArray?>(null) }
    var isImporting by remember { mutableStateOf(importing) }
    DisposableEffect(Unit) {
        onDispose {
            pendingKey?.fill(0)
            pendingKey = null
        }
    }
    PreferenceHubCard(title = stringResource(R.string.settings_import_key_sheet_title)) {
        Column(Modifier.padding(PreferenceHubCardPadding)) {
            Text(
                text = stringResource(R.string.settings_import_key_sheet_explanation),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            AppOutlinedTextField(
                value = importHex,
                onValueChange = {
                    importHex = sanitizePrivateKeyHexInput(it)
                    onError(null)
                },
                label = { Text(stringResource(R.string.settings_import_key_key_input_label)) },
                placeholder = { Text(stringResource(R.string.settings_import_key_key_input_placeholder)) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                singleLine = false,
                minLines = 2,
                enabled = !busy,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = PRIVATE_KEY_KEYBOARD_OPTIONS,
            )
            OutlinedButton(
                onClick = {
                    when (val step = importKeyStep(importHex)) {
                        ImportKeyStep.InvalidHex -> onError(invalidHexMessage)
                        ImportKeyStep.InvalidKey -> onError(invalidKeyMessage)
                        is ImportKeyStep.Confirm -> {
                            onError(null)
                            pendingKey?.fill(0)
                            pendingKey = step.key
                        }
                    }
                },
                enabled = !busy && importHex.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isImporting) {
                        FilledButtonProgress()
                    }
                    Text(
                        if (isImporting) {
                            stringResource(R.string.settings_import_key_importing)
                        } else {
                            stringResource(R.string.settings_import_key_import)
                        },
                    )
                }
            }
        }
    }

    pendingKey?.let { key ->
        ReplaceIdentityConfirmDialog(
            onDismiss = {
                key.fill(0)
                pendingKey = null
            },
            onConfirm = {
                pendingKey = null
                launchPrivateKeyImport(
                    scope,
                    PrivateKeyImport(
                        key = key,
                        featureDisabledMessage = featureDisabledMessage,
                        rejectedMessage = rejectedMessage,
                        sessionText = sessionText,
                        onError = onError,
                        onBusyChange = onBusyChange,
                        onImportingChange = { isImporting = it },
                        onImport = onImportPrivateKey,
                        onCleared = { importHex = "" },
                        onHapticSuccess = { haptics.success() },
                        onSuccess = onSuccess,
                    ),
                )
            },
        )
    }
}

@Composable
internal fun ReplaceIdentityConfirmDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmAlertDialog(
        title = stringResource(R.string.settings_regenerate_identity_alert_replace_title),
        message = stringResource(R.string.settings_regenerate_identity_alert_replace_message),
        confirmLabel = stringResource(R.string.settings_regenerate_identity_alert_replace_confirm),
        dismissLabel = stringResource(R.string.localizable_common_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmButtonColors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
    )
}

sealed interface ImportKeyStep {
    data object InvalidHex : ImportKeyStep

    data object InvalidKey : ImportKeyStep

    @Immutable
    class Confirm(val key: ByteArray) : ImportKeyStep
}

fun importKeyStep(hexInput: String): ImportKeyStep {
    if (!isPrivateKeyHexLength(hexInput)) return ImportKeyStep.InvalidHex
    val parsed = parsePrivateKeyHex(hexInput) ?: return ImportKeyStep.InvalidKey
    return ImportKeyStep.Confirm(parsed)
}

fun identityWriteErrorMessage(
    error: Throwable,
    featureDisabled: String,
    deviceRejected: String,
    sessionText: (Throwable) -> String,
): String {
    val bridge = error as? MeshBridgeException
    return when (bridge?.code) {
        BridgeErrorCode.FEATURE_DISABLED -> featureDisabled
        BridgeErrorCode.DEVICE_ERROR -> deviceRejected
        else -> sessionText(error)
    }
}

internal interface IdentityWriteRequest {
    val featureDisabledMessage: String
    val rejectedMessage: String
    val sessionText: (Throwable) -> String
    val onError: (String?) -> Unit
    val onBusyChange: (Boolean) -> Unit
    val onImportingChange: (Boolean) -> Unit
    val onCleared: () -> Unit
    val onHapticSuccess: () -> Unit
    val onSuccess: () -> Unit
}

internal data class PrivateKeyImport(
    val key: ByteArray,
    override val featureDisabledMessage: String,
    override val rejectedMessage: String,
    override val sessionText: (Throwable) -> String,
    override val onError: (String?) -> Unit,
    override val onBusyChange: (Boolean) -> Unit,
    override val onImportingChange: (Boolean) -> Unit,
    val onImport: suspend (ByteArray) -> Unit,
    override val onCleared: () -> Unit,
    override val onHapticSuccess: () -> Unit,
    override val onSuccess: () -> Unit,
) : IdentityWriteRequest

internal val PRIVATE_KEY_KEYBOARD_OPTIONS = KeyboardOptions(
    capitalization = KeyboardCapitalization.Characters,
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Password,
    imeAction = ImeAction.Done,
)

internal fun launchPrivateKeyImport(scope: CoroutineScope, request: PrivateKeyImport) {
    if (!scope.isActive) {
        request.key.fill(0)
        return
    }
    val job = launchIdentityWrite(scope, request) {
        try {
            request.onImport(request.key)
        } finally {
            request.key.fill(0)
        }
    }
    job.invokeOnCompletion { request.key.fill(0) }
}

@Suppress("TooGenericExceptionCaught")
internal fun launchIdentityWrite(
    scope: CoroutineScope,
    request: IdentityWriteRequest,
    write: suspend () -> Unit,
): Job {
    request.onImportingChange(true)
    request.onBusyChange(true)
    request.onError(null)
    return scope.launch {
        try {
            write()
            request.onCleared()
            request.onHapticSuccess()
            request.onSuccess()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            request.onError(
                identityWriteErrorMessage(
                    error,
                    request.featureDisabledMessage,
                    request.rejectedMessage,
                    request.sessionText,
                ),
            )
        } finally {
            request.onImportingChange(false)
            request.onBusyChange(false)
        }
    }
}
