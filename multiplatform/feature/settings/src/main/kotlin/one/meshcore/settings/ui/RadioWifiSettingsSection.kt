package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.connection.WifiSettingsSupport
import one.meshcore.core.resources.R
import one.meshcore.settings.RadioWifiConfirmation
import one.meshcore.settings.RadioWifiEditorValidation
import one.meshcore.settings.RadioWifiState
import one.meshcore.settings.RadioWifiViewModel
import one.meshcore.settings.confirm
import one.meshcore.settings.loadEditor
import one.meshcore.settings.refresh
import one.meshcore.settings.requestSave
import one.meshcore.settings.setWifiEnabled
import one.meshcore.ui.AppOutlinedPasswordField
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubValueRow
import one.meshcore.ui.icons.AppIcons

private val RADIO_WIFI_EDITOR_MAX_WIDTH = 600.dp

@Composable
fun RadioWifiDialogHost(model: RadioWifiViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    if (state.editorOpen) RadioWifiEditorDialog(model)
    state.confirmation?.let { action ->
        ConfirmAlertDialog(
            title = confirmationTitle(action),
            message = confirmationMessage(action, model, state),
            confirmLabel = confirmationLabel(action),
            dismissLabel = stringResource(R.string.localizable_common_cancel),
            onConfirm = { model.scope.launch { model.confirm(action) } },
            onDismiss = { model.dismissConfirmation(action) },
        )
    }
    state.errorMessage?.let { message ->
        ThreadErrorDialog(
            message = message,
            onDismiss = model::dismissError,
            onRetry = if (state.editorOpen) {
                null
            } else {
                { model.scope.launch { model.refresh() } }
            },
        )
    }
}

@Composable
private fun confirmationTitle(action: RadioWifiConfirmation): String = stringResource(
    when (action) {
        is RadioWifiConfirmation.Save -> R.string.settings_radio_wi_fi_alert_save_title
        is RadioWifiConfirmation.Disable -> R.string.settings_radio_wi_fi_alert_turn_off_title
        is RadioWifiConfirmation.Clear -> R.string.settings_radio_wi_fi_alert_clear_title
        is RadioWifiConfirmation.Reboot -> R.string.settings_radio_wi_fi_alert_reboot_title
    },
)

@Composable
private fun confirmationMessage(
    action: RadioWifiConfirmation,
    model: RadioWifiViewModel,
    state: RadioWifiState,
): String = when (action) {
    is RadioWifiConfirmation.Save, is RadioWifiConfirmation.Disable ->
        stringResource(R.string.settings_radio_wi_fi_alert_wifi_transport_message)
    is RadioWifiConfirmation.Clear -> stringResource(
        if (model.transportIsWifi) {
            R.string.settings_radio_wi_fi_alert_clear_wifi_message
        } else {
            R.string.settings_radio_wi_fi_alert_clear_message
        },
    )
    is RadioWifiConfirmation.Reboot -> when {
        !state.wifiEnabled -> stringResource(R.string.settings_radio_wi_fi_alert_reboot_disabled)
        state.networkName != null -> stringResource(
            R.string.settings_radio_wi_fi_alert_reboot_join,
            state.networkName.orEmpty(),
        )
        else -> stringResource(R.string.settings_radio_wi_fi_alert_reboot_restart)
    }
}

@Composable
private fun confirmationLabel(action: RadioWifiConfirmation): String = stringResource(
    when (action) {
        is RadioWifiConfirmation.Save -> R.string.localizable_common_save
        is RadioWifiConfirmation.Disable -> R.string.settings_radio_wi_fi_alert_turn_off_confirm
        is RadioWifiConfirmation.Clear -> R.string.settings_radio_wi_fi_clear
        is RadioWifiConfirmation.Reboot -> R.string.settings_device_actions_alert_reboot_confirm
    },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RadioWifiEditorDialog(model: RadioWifiViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    var showPassword by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    var didFocus by remember { mutableStateOf(false) }
    LaunchedEffect(state.isBusy) {
        if (!state.isBusy && !didFocus) {
            focus.requestFocus()
            didFocus = true
        }
    }
    McModalBottomSheet(
        onDismiss = { if (!model.state.value.isWriting) model.setEditorOpen(false) },
        dismissEnabled = !state.isWriting,
    ) { _ ->
        Box(Modifier.fillMaxWidth().padding(bottom = 24.dp), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = RADIO_WIFI_EDITOR_MAX_WIDTH).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(PreferenceHubCardPadding),
            ) {
                Text(
                    text = stringResource(R.string.settings_radio_wi_fi_network_name),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                if (state.isBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                AppOutlinedTextField(
                    value = state.ssidField,
                    onValueChange = model::editSsid,
                    label = { Text(stringResource(R.string.settings_radio_wi_fi_network_name)) },
                    singleLine = true,
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                )
                AppOutlinedPasswordField(
                    value = state.passwordField,
                    onValueChange = model::editPassword,
                    label = { Text(stringResource(R.string.settings_radio_wi_fi_password)) },
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                    visible = showPassword,
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    onKeyboardAction = {
                        if (model.canSave) model.scope.launch { model.requestSave() }
                    },
                    trailingIcon = {
                        IconButton(enabled = !state.isBusy, onClick = { showPassword = !showPassword }) {
                            Icon(
                                painter = painterResource(
                                    if (showPassword) AppIcons.VisibilityOff else AppIcons.Visibility,
                                ),
                                stringResource(
                                    if (showPassword) {
                                        R.string.settings_radio_wi_fi_hide_password
                                    } else {
                                        R.string.settings_radio_wi_fi_show_password
                                    },
                                ),
                            )
                        }
                    },
                )
                Text(
                    stringResource(
                        when (model.editorValidation) {
                            RadioWifiEditorValidation.VALID -> R.string.settings_radio_wi_fi_editor_footer
                            RadioWifiEditorValidation.EMPTY_NAME -> R.string.settings_radio_wi_fi_editor_empty_name
                            RadioWifiEditorValidation.NAME_LENGTH -> R.string.settings_radio_wi_fi_editor_name_length
                            RadioWifiEditorValidation.PASSWORD_LENGTH ->
                                R.string.settings_radio_wi_fi_editor_password_length
                            RadioWifiEditorValidation.UNSUPPORTED_CHARACTER ->
                                R.string.settings_radio_wi_fi_editor_unsupported_character
                        },
                    ),
                    modifier = Modifier.padding(vertical = PreferenceHubCardPadding),
                )
                Button(
                    enabled = model.canSave,
                    onClick = { model.scope.launch { model.requestSave() } },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.localizable_common_save)) }
            }
        }
    }
}

@Composable
internal fun RadioWifiRefreshRow(model: RadioWifiViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    if (!model.supportsRadioCli || state.support == WifiSettingsSupport.UNAVAILABLE) return
    ListItem(
        trailingContent = {
            IconButton(
                enabled = model.canRefresh,
                onClick = { model.scope.launch { model.refresh() } },
            ) {
                Icon(
                    painter = painterResource(AppIcons.Refresh),
                    stringResource(R.string.remotenodes_remote_nodes_status_refresh),
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) { Text(stringResource(R.string.settings_connection_link_radio_wi_fi)) }
    if (state.isBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
}

@Composable
internal fun RadioWifiSection(model: RadioWifiViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    if (state.support != WifiSettingsSupport.SUPPORTED) return
    PreferenceHubSegmentedGroup {
        row {
            ListItem(
                trailingContent = {
                    Switch(checked = state.wifiEnabled, onCheckedChange = null, enabled = model.canRunCommands)
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = state.wifiEnabled,
                    enabled = model.canRunCommands,
                    role = Role.Switch,
                    onValueChange = { enabled -> model.scope.launch { model.setWifiEnabled(enabled) } },
                ),
            ) { Text(stringResource(R.string.settings_radio_wi_fi_enabled)) }
        }
        row {
            PreferenceHubValueRow(
                stringResource(R.string.settings_radio_wi_fi_status),
                stringResource(
                    if (state.statusConnected) {
                        R.string.settings_radio_wi_fi_status_connected
                    } else {
                        R.string.settings_radio_wi_fi_status_not_connected
                    },
                ),
            )
        }
        state.ipAddress?.let { ip ->
            row { PreferenceHubValueRow(stringResource(R.string.settings_radio_wi_fi_ip_address), ip) }
        }
        row {
            ListItem(
                supportingContent = {
                    Text(
                        state.networkName ?: stringResource(R.string.settings_radio_wi_fi_network_not_set),
                    )
                },
                trailingContent = { Icon(painter = painterResource(AppIcons.Edit), contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().clickable(enabled = model.canEditNetwork) {
                    model.setEditorOpen(true)
                    model.scope.launch { model.loadEditor() }
                },
            ) { Text(stringResource(R.string.settings_radio_wi_fi_network)) }
        }
    }
    PreferenceHubFooter(stringResource(R.string.settings_radio_wi_fi_footer))
    Column(Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding)) {
        if (state.rebootPending) {
            Button(onClick = model::requestReboot, enabled = model.canRunCommands, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_radio_wi_fi_reboot_to_apply))
            }
        }
        OutlinedButton(
            onClick = model::requestClear,
            enabled = model.canClear,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.settings_radio_wi_fi_clear)) }
    }
}
