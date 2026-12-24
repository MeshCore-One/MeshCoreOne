package one.meshcore.remotenode.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.contact.displayName
import one.meshcore.contact.isFloodRouted
import one.meshcore.core.resources.R
import one.meshcore.model.RemoteNodeRole
import one.meshcore.remotenode.MAX_REMOTE_PASSWORD_BYTES
import one.meshcore.remotenode.passwordFitsByteLimit
import one.meshcore.settings.ui.SettingsToggleRow
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppOutlinedPasswordField
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PathHopChipRow
import one.meshcore.ui.PoliteLiveRegion
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubFormScroll
import one.meshcore.ui.rememberAppHaptics

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NodeAuthenticationSheet(
    viewModel: NodeAuthViewModel,
    contact: ContactDto,
    role: RemoteNodeRole,
    onSuccess: (RemoteNodeSessionDto) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hideNodeDetails: Boolean = false,
    customTitle: String? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val haptics = rememberAppHaptics()

    LaunchedEffect(viewModel, contact.id) {
        viewModel.loadSavedPassword()
        viewModel.loadPath()
    }

    LaunchedEffect(state.errorMessage) {
        if (state.errorMessage != null) haptics.failure()
    }

    val title = customTitle ?: stringResource(
        if (role == RemoteNodeRole.ROOM_SERVER) {
            R.string.remotenodes_remote_nodes_auth_join_room
        } else {
            R.string.remotenodes_remote_nodes_auth_management
        },
    )

    val dismissAuth = {
        viewModel.cancel()
        onDismiss()
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = title,
                onBack = dismissAuth,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(vertical = SECTION_PADDING),
            verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
        ) {
            Column(
                modifier = preferenceHubFormScroll(),
                verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
            ) {
                if (!hideNodeDetails) {
                    NodeDetailsSection(name = contact.displayName, role = role)
                }
                AuthenticationSection(state = state, viewModel = viewModel)
                PathSection(
                    state = state,
                    contact = contact,
                    viewModel = viewModel,
                )
            }
            ConnectButton(
                role = role,
                isAuthenticating = state.isAuthenticating,
                onConnect = {
                    viewModel.authenticate { session ->
                        onDismiss()
                        onSuccess(session)
                    }
                },
            )
        }
    }
}

@Composable
private fun NodeDetailsSection(name: String, role: RemoteNodeRole) {
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.remotenodes_remote_nodes_auth_node_details),
    ) {
        row {
            ListItem(
                trailingContent = {
                    Text(
                        text = name,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.remotenodes_remote_nodes_auth_name))
            }
        }
        row {
            val typeFigure = stringResource(
                when (role) {
                    RemoteNodeRole.ROOM_SERVER -> R.string.remotenodes_remote_nodes_auth_type_room
                    RemoteNodeRole.SENSOR -> R.string.remotenodes_remote_nodes_auth_type_sensor
                    RemoteNodeRole.REPEATER -> R.string.remotenodes_remote_nodes_auth_type_repeater
                },
            )
            ListItem(
                trailingContent = {
                    Text(
                        text = typeFigure,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.remotenodes_remote_nodes_auth_type))
            }
        }
    }
}

@Composable
private fun AuthenticationSection(state: NodeAuthState, viewModel: NodeAuthViewModel) {
    PreferenceHubCard(
        title = stringResource(R.string.remotenodes_remote_nodes_auth_authentication),
    ) {
        AppOutlinedPasswordField(
            value = state.password,
            onValueChange = viewModel::setPassword,
            label = { Text(stringResource(R.string.remotenodes_remote_nodes_auth_password)) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PreferenceHubCardPadding),
        )
        ToggleRow(
            label = stringResource(R.string.remotenodes_remote_nodes_auth_remember_password),
            checked = state.rememberPassword,
            onCheckedChange = viewModel::setRememberPassword,
        )
        AuthenticationFooter(state = state)
    }
}

@Composable
internal fun AuthenticationFooter(state: NodeAuthState) {
    val error = state.errorMessage
    when {
        error != null -> {
            val errorText = when (error) {
                NodeAuthError.Timeout -> stringResource(R.string.remotenodes_remote_nodes_auth_no_reply)
                NodeAuthError.SensorAdminRequired -> stringResource(
                    R.string.remotenodes_remote_nodes_sensor_admin_required,
                )
                is NodeAuthError.Message -> error.text
            }
            val spoken = authErrorSpokenLabel(
                errorText,
                stringResource(authErrorSpokenResource()),
            )
            ListItem(
                leadingContent = {
                    Icon(
                        painter = painterResource(NODE_AUTH_ERROR_ICON),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = spoken },
            ) {
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        !passwordFitsByteLimit(state.password) -> PreferenceHubStatusRow(
            stringResource(
                R.string.localizable_error_remote_node_invalid_password_length,
                MAX_REMOTE_PASSWORD_BYTES,
            ),
        )
        state.isWaitingForRadio -> PreferenceHubStatusRow(
            stringResource(R.string.remotenodes_remote_nodes_auth_waiting_for_radio),
        )
        state.isRetryingViaFlood -> PreferenceHubStatusRow(
            stringResource(R.string.remotenodes_remote_nodes_auth_flood_retry_status),
        )
    }
    if (state.waitingForRadioAnnouncement) {
        PoliteLiveRegion(stringResource(R.string.remotenodes_remote_nodes_auth_waiting_for_radio))
    }
}

@Composable
internal fun ConnectButton(role: RemoteNodeRole, isAuthenticating: Boolean, onConnect: () -> Unit) {
    Button(
        onClick = onConnect,
        enabled = !isAuthenticating,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SECTION_PADDING),
    ) {
        if (isAuthenticating) {
            FilledButtonProgress()
        }
        Text(
            stringResource(
                if (role == RemoteNodeRole.ROOM_SERVER) {
                    R.string.remotenodes_remote_nodes_auth_join_room
                } else {
                    R.string.remotenodes_remote_nodes_auth_connect
                },
            ),
        )
    }
}

@Composable
internal fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    disabledHint: String? = null,
) {
    SettingsToggleRow(
        label = label,
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = if (disabledHint != null) {
            Modifier.semantics { stateDescription = disabledHint }
        } else {
            Modifier
        },
    )
}

private val SECTION_PADDING = 16.dp
private val SECTION_SPACING = 12.dp

internal val NODE_AUTH_ERROR_ICON get() = AppIcons.Error

@Composable
internal fun PathSection(state: NodeAuthState, contact: ContactDto, viewModel: NodeAuthViewModel) {
    val choice = signInPathFooter(
        hasStoredRoute = !contact.isFloodRouted,
        floodRouting = state.useFloodRouting,
        fallbackEnabled = state.pathFallbackEnabled,
        isAuthenticating = state.isAuthenticating,
    )
    val message = stringResource(choice.message.textResource())
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.remotenodes_remote_nodes_auth_path),
    ) {
        when {
            choice.showsNoRouteLabel -> row(key = "no_route") {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.remotenodes_remote_nodes_auth_no_route_set),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            choice.showsSavedHops -> row(key = "saved_hops") {
                ResolvedPathPreview(
                    contact = contact,
                    contacts = state.pathContacts,
                    discovered = state.pathDiscovered,
                    userLocation = state.pathUserLocation,
                )
            }
        }
        row(key = "flood_routing") {
            ToggleRow(
                label = stringResource(R.string.remotenodes_remote_nodes_auth_flood_routing),
                checked = choice.showsFloodRoutingOn,
                onCheckedChange = viewModel::setUseFloodRouting,
                enabled = choice.canChangeFloodRouting,
                disabledHint = if (choice.canChangeFloodRouting) null else message,
            )
        }
    }
    PreferenceHubFooter(text = message)
}

private fun SignInPathMessage.textResource() = when (this) {
    SignInPathMessage.NO_ROUTE -> R.string.remotenodes_remote_nodes_auth_no_route_footer
    SignInPathMessage.FLOOD -> R.string.remotenodes_remote_nodes_auth_flood_footer
    SignInPathMessage.PATH -> R.string.remotenodes_remote_nodes_auth_path_footer
    SignInPathMessage.PATH_KEPT -> R.string.remotenodes_remote_nodes_auth_path_footer_kept
}

@Composable
private fun ResolvedPathPreview(
    contact: ContactDto,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNodeRecord>,
    userLocation: UserLocation?,
) {
    val path = rememberResolvedNodePath(contact, contacts, discovered, userLocation)
    if (path.hops.isEmpty()) {
        Text(
            text = path.summary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .padding(horizontal = PreferenceHubCardPadding, vertical = AUTH_PATH_SUMMARY_VERTICAL)
                .semantics { contentDescription = path.summarySpoken },
        )
        return
    }
    var expanded by remember { mutableStateOf(false) }
    val description = stringResource(
        if (expanded) {
            R.string.android_chats_message_action_expanded
        } else {
            R.string.android_chats_message_action_collapsed
        },
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { expanded = !expanded }
            .padding(horizontal = PreferenceHubCardPadding, vertical = AUTH_PATH_SUMMARY_VERTICAL)
            .semantics(mergeDescendants = true) {
                contentDescription = path.summarySpoken
                stateDescription = description
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PathHopChipRow(
            hops = path.hops.map { it.hex },
            modifier = Modifier.weight(1f),
        )
        Icon(
            painter = painterResource(if (expanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
            contentDescription = null,
        )
    }
    if (expanded) {
        path.hops.forEach { hop ->
            ResolvedPathHopLine(
                hop,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubCardPadding, vertical = AUTH_PATH_HOP_VERTICAL),
            )
        }
    }
}

private val AUTH_PATH_SUMMARY_VERTICAL = 8.dp
private val AUTH_PATH_HOP_VERTICAL = 4.dp

internal fun authErrorSpokenResource() = R.string.remotenodes_remote_nodes_auth_error_prefix

internal fun authErrorSpokenLabel(errorText: String, prefixTemplate: String): String =
    formatTemplate(prefixTemplate, listOf(errorText))
