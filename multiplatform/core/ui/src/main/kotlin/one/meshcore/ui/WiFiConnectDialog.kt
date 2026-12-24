package one.meshcore.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import one.meshcore.connection.WifiAddressValidator
import one.meshcore.core.resources.R

@Composable
internal fun WiFiConnectButton(connecting: Boolean, isEditing: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
    ) {
        if (connecting) {
            FilledButtonProgress()
        }
        Text(
            if (connecting) {
                stringResource(R.string.onboarding_wifi_connection_connecting)
            } else if (isEditing) {
                stringResource(R.string.settings_wifi_edit_save_changes)
            } else {
                stringResource(R.string.onboarding_wifi_connection_connect)
            },
        )
    }
}

const val DEFAULT_WIFI_PORT = "5000"

private val FIELD_GAP = 12.dp

@Composable
fun WiFiConnectDialog(
    onDismiss: () -> Unit,
    connecting: Boolean,
    onConnect: (host: String, port: Int) -> Unit,
    initialHost: String = "",
    initialPort: String = DEFAULT_WIFI_PORT,
    isEditing: Boolean = false,
    error: String? = null,
    allowDismissWhileConnecting: Boolean = false,
) {
    var host by remember { mutableStateOf(initialHost) }
    var port by remember { mutableStateOf(initialPort) }
    var portError by remember { mutableStateOf(false) }
    val portFocus = remember { FocusRequester() }

    fun submit() {
        val parsed = port.toIntOrNull()
        if (parsed == null || !WifiAddressValidator.isValidPort(port)) {
            portError = true
        } else {
            onConnect(host.trim(), parsed)
        }
    }

    val dismissAllowed = !connecting || allowDismissWhileConnecting
    AlertDialog(
        onDismissRequest = { if (dismissAllowed) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = dismissAllowed,
            dismissOnClickOutside = dismissAllowed,
        ),
        title = {
            Text(
                text = stringResource(
                    if (isEditing) {
                        R.string.settings_wifi_edit_title
                    } else {
                        R.string.onboarding_wifi_connection_title
                    },
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(FIELD_GAP),
            ) {
                AppOutlinedTextField(
                    value = host,
                    onValueChange = { host = WifiAddressValidator.sanitizeHostInput(it) },
                    label = { Text(stringResource(R.string.onboarding_wifi_connection_ip_address_placeholder)) },
                    singleLine = true,
                    keyboardOptions = WIFI_HOST_KEYBOARD,
                    keyboardActions = wifiHostKeyboardActions(portFocus),
                    enabled = !connecting,
                    trailingIcon = textFieldClearTrailingIcon(
                        value = host,
                        contentDescription = stringResource(
                            R.string.onboarding_wifi_connection_ip_address_clear_accessibility,
                        ),
                        enabled = !connecting,
                        onClear = { host = "" },
                    ),
                )
                AppOutlinedTextField(
                    value = port,
                    onValueChange = {
                        port = it
                        portError = false
                    },
                    label = { Text(stringResource(R.string.onboarding_wifi_connection_port_placeholder)) },
                    singleLine = true,
                    isError = portError,
                    keyboardOptions = WIFI_PORT_KEYBOARD,
                    keyboardActions = wifiPortKeyboardActions(::submit),
                    modifier = Modifier.focusRequester(portFocus),
                    enabled = !connecting,
                    trailingIcon = textFieldClearTrailingIcon(
                        value = port,
                        contentDescription = stringResource(
                            R.string.onboarding_wifi_connection_port_clear_accessibility,
                        ),
                        enabled = !connecting,
                        onClear = { port = "" },
                    ),
                )
                if (portError) {
                    FormErrorRow(
                        stringResource(R.string.onboarding_wifi_connection_error_invalid_port),
                    )
                } else {
                    error?.let { FormErrorRow(it) }
                }
                Text(
                    text = stringResource(R.string.onboarding_wifi_connection_connection_details_footer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            WiFiConnectButton(
                connecting = connecting,
                isEditing = isEditing,
                enabled = WifiAddressValidator.isValidHost(host) && !connecting,
                onClick = ::submit,
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = dismissAllowed) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}
