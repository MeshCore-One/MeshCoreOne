package one.meshcore.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import one.meshcore.connection.CompanionAssociation
import one.meshcore.core.resources.R

@Composable
fun ConfirmAlertDialog(
    title: String,
    message: String?,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmColor: Color = Color.Unspecified,
    confirmButtonColors: ButtonColors = ButtonDefaults.textButtonColors(),
    confirmEnabled: Boolean = true,
    confirmModifier: Modifier = Modifier,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = message?.takeIf { it.isNotEmpty() }?.let { body -> { Text(body) } },
        confirmButton = {
            val resolvedButtonColors = if (confirmColor != Color.Unspecified) {
                ButtonDefaults.textButtonColors(contentColor = confirmColor)
            } else {
                confirmButtonColors
            }
            TextButton(
                onClick = onConfirm,
                enabled = confirmEnabled,
                colors = resolvedButtonColors,
                modifier = confirmModifier,
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(dismissLabel) }
        },
    )
}

@Composable
fun AcknowledgedAlertDialog(title: String, message: String, confirmLabel: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(confirmLabel) }
        },
    )
}

@Composable
fun SystemPairingSetupDialog(accessories: List<CompanionAssociation>, onForget: () -> Unit, onCancel: () -> Unit) {
    if (accessories.isEmpty()) return
    val plural = accessories.size > 1
    val title = if (!plural) {
        formatTemplate(
            stringResource(R.string.settings_device_selection_setup_title),
            listOf(accessories.first().name),
        )
    } else {
        stringResource(R.string.settings_device_selection_setup_title_generic)
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(SystemPairingSetupMetrics.topPadding),
            ) {
                Text(
                    stringResource(
                        if (plural) {
                            R.string.android_settings_device_selection_setup_message_plural
                        } else {
                            R.string.android_settings_device_selection_setup_message
                        },
                    ),
                )
                if (plural) {
                    accessories.forEach { accessory ->
                        Text(
                            text = accessory.name,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.settings_device_selection_setup_conversations),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onForget) {
                Text(
                    text = stringResource(
                        if (plural) {
                            R.string.settings_device_selection_forget_these_devices
                        } else {
                            R.string.settings_device_selection_forget_this_device
                        },
                    ),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AlertDialogCard(
    title: String,
    message: String?,
    confirmLabel: String,
    onConfirm: () -> Unit,
    dismissLabel: String? = null,
    onDismiss: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.widthIn(min = DialogCardMetrics.minWidth, max = DialogCardMetrics.maxWidth),
        shape = AlertDialogDefaults.shape,
        color = AlertDialogDefaults.containerColor,
        tonalElevation = AlertDialogDefaults.TonalElevation,
    ) {
        Column(modifier = Modifier.padding(DialogCardMetrics.contentPadding)) {
            ProvideTextStyle(MaterialTheme.typography.headlineSmall) {
                Text(
                    text = title,
                    color = AlertDialogDefaults.titleContentColor,
                    modifier = Modifier.padding(bottom = DialogCardMetrics.titleBottomSpacing),
                )
            }
            message?.takeIf { it.isNotEmpty() }?.let { body ->
                Box(modifier = Modifier.padding(bottom = DialogCardMetrics.bodyBottomSpacing)) {
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                        Text(text = body, color = AlertDialogDefaults.textContentColor)
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(
                    space = DialogCardMetrics.buttonSpacing,
                    alignment = Alignment.End,
                ),
                verticalArrangement = Arrangement.spacedBy(DialogCardMetrics.buttonSpacing),
            ) {
                if (dismissLabel != null && onDismiss != null) {
                    TextButton(onClick = onDismiss) { Text(dismissLabel) }
                }
                TextButton(onClick = onConfirm, enabled = confirmEnabled) { Text(confirmLabel) }
            }
        }
    }
}

private object DialogCardMetrics {
    val minWidth = 280.dp
    val maxWidth = 560.dp
    val contentPadding = 24.dp
    val titleBottomSpacing = 16.dp
    val bodyBottomSpacing = 24.dp
    val buttonSpacing = 8.dp
}

internal object SystemPairingSetupMetrics {
    val topPadding = PreferenceHubTopPadding
}
