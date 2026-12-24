package one.meshcore.pathedit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.contact.displayName
import one.meshcore.core.resources.R
import one.meshcore.pathedit.AddHopIntent
import one.meshcore.pathedit.PathHop
import one.meshcore.pathedit.PathManagementViewModel
import one.meshcore.pathedit.clearError
import one.meshcore.pathedit.initializeEditablePath
import one.meshcore.pathedit.loadContacts
import one.meshcore.pathedit.moveRepeater
import one.meshcore.pathedit.removeRepeater
import one.meshcore.pathedit.resetPath
import one.meshcore.pathedit.saveEditedPath
import one.meshcore.pathedit.setDirectRouting
import one.meshcore.pathedit.setInsertionIntent
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.ButtonIconLabel
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.rememberAppHaptics

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PathEditingSheet(
    viewModel: PathManagementViewModel,
    contact: ContactDto,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val commitScope = viewModel.scope
    val haptics = rememberAppHaptics()
    var showDirectConfirm by remember { mutableStateOf(false) }
    var showFloodConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(
        viewModel,
        contact.id,
        contact.radioID,
        contact.publicKey.contentHashCode(),
        contact.lastModified,
    ) {
        viewModel.loadContacts(contact.radioID)
        viewModel.initializeEditablePath(contact)
    }

    if (state.insertionIntent != null) {
        val addHopBackState = rememberNavigationEventState(NavigationEventInfo.None)
        NavigationBackHandler(
            state = addHopBackState,
            isBackEnabled = true,
            onBackCompleted = { viewModel.setInsertionIntent(null) },
        )
        AddHopPickerScreen(source = viewModel, onBack = { viewModel.setInsertionIntent(null) }, modifier = modifier)
        return
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.contacts_path_edit_title),
                onBack = onDismiss,
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Text(
                text = stringResource(R.string.contacts_path_edit_description, contact.displayName),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(PathEditMetrics.rowInset),
            )
            if (state.editablePath.isEmpty()) {
                PathEditingEmptyState(
                    contactName = contact.displayName,
                    onAddHop = { viewModel.setInsertionIntent(AddHopIntent.APPEND) },
                    onDirect = { showDirectConfirm = true },
                    onFlood = { showFloodConfirm = true },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            } else {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    item {
                        PreferenceHubSegmentedGroup(
                            title = stringResource(R.string.contacts_path_edit_current_path),
                        ) {
                            state.editablePath.forEachIndexed { index, hop ->
                                row(key = "${hop.hashHex}_$index") {
                                    PathEditingHopRow(
                                        hop = hop,
                                        index = index,
                                        total = state.editablePath.size,
                                        onMoveUp = {
                                            haptics.tap()
                                            viewModel.moveRepeater(index, index - 1)
                                        },
                                        onMoveDown = {
                                            haptics.tap()
                                            viewModel.moveRepeater(index, index + 2)
                                        },
                                        onRemove = {
                                            haptics.tap()
                                            viewModel.removeRepeater(index)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                PathEditingAddHopCta(
                    isPathFull = viewModel.isPathFull(),
                    maxHopCount = viewModel.maxHopCount(),
                    onAddHop = { viewModel.setInsertionIntent(AddHopIntent.APPEND) },
                )
                Button(
                    onClick = {
                        commitScope.launch {
                            if (viewModel.saveEditedPath(contact)) {
                                haptics.success()
                                onDismiss()
                            }
                        }
                    },
                    enabled = !state.isSettingPath,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PathEditMetrics.rowInset),
                ) {
                    Text(stringResource(R.string.contacts_common_save))
                }
            }
        }
    }

    state.errorMessage?.let { error ->
        AcknowledgedAlertDialog(
            title = stringResource(R.string.contacts_common_error),
            message = error.text(),
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = { viewModel.clearError() },
        )
    }

    if (showDirectConfirm) {
        PathEditingRoutingConfirmDialog(
            title = stringResource(R.string.contacts_path_edit_direct_routing_confirm_title),
            message = stringResource(
                R.string.contacts_path_edit_direct_routing_confirm_message,
                contact.displayName,
                contact.displayName,
            ),
            confirmLabel = stringResource(R.string.contacts_path_edit_direct_routing_confirm_confirm),
            onConfirm = {
                showDirectConfirm = false
                commitScope.launch {
                    if (viewModel.setDirectRouting(contact)) {
                        haptics.selection()
                        onDismiss()
                    }
                }
            },
            onDismiss = { showDirectConfirm = false },
        )
    }

    if (showFloodConfirm) {
        PathEditingRoutingConfirmDialog(
            title = stringResource(R.string.contacts_path_edit_flood_routing_confirm_title),
            message = stringResource(
                R.string.contacts_path_edit_flood_routing_confirm_message,
                contact.displayName,
            ),
            confirmLabel = stringResource(R.string.contacts_path_edit_flood_routing_confirm_confirm),
            onConfirm = {
                showFloodConfirm = false
                commitScope.launch {
                    if (viewModel.resetPath(contact)) {
                        haptics.selection()
                        onDismiss()
                    }
                }
            },
            onDismiss = { showFloodConfirm = false },
        )
    }
}

@Composable
internal fun PathEditingEmptyState(
    contactName: String,
    onAddHop: () -> Unit,
    onDirect: () -> Unit,
    onFlood: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(PathEditMetrics.rowInset),
        verticalArrangement = Arrangement.spacedBy(PathEditMetrics.rowVerticalPadding, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painter = painterResource(PATH_EDIT_EMPTY_ICON),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(stringResource(R.string.contacts_path_edit_empty_title), style = MaterialTheme.typography.titleMedium)
        Text(
            text = stringResource(R.string.contacts_path_edit_empty_description, contactName),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onAddHop, modifier = Modifier.fillMaxWidth()) {
            ButtonIconLabel(stringResource(R.string.contacts_path_edit_add_hop), PATH_EDIT_ADD_HOP_ICON)
        }
        OutlinedButton(onClick = onDirect, modifier = Modifier.fillMaxWidth()) {
            ButtonIconLabel(stringResource(R.string.contacts_path_edit_use_direct_routing), PATH_EDIT_DIRECT_ICON)
        }
        OutlinedButton(onClick = onFlood, modifier = Modifier.fillMaxWidth()) {
            ButtonIconLabel(stringResource(R.string.contacts_path_edit_use_flood_routing), PATH_EDIT_FLOOD_ICON)
        }
    }
}

@Composable
internal fun PathEditingAddHopCta(isPathFull: Boolean, maxHopCount: Int, onAddHop: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(PathEditMetrics.rowInset)) {
        Button(onClick = onAddHop, enabled = !isPathFull, modifier = Modifier.fillMaxWidth()) {
            ButtonIconLabel(
                title = if (isPathFull) {
                    stringResource(R.string.contacts_path_edit_max_hops_reached)
                } else {
                    stringResource(R.string.contacts_path_edit_add_hop)
                },
                icon = if (isPathFull) PATH_EDIT_PATH_FULL_ICON else PATH_EDIT_ADD_HOP_ICON,
            )
        }
        if (isPathFull) {
            PreferenceHubFooter(
                stringResource(R.string.contacts_path_edit_max_hops_footer, maxHopCount),
                applyHorizontalPadding = false,
            )
        }
    }
}

@Composable
internal fun PathEditingHopRow(
    hop: PathHop,
    index: Int,
    total: Int,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
) {
    val name = hop.resolvedName
    val spoken = if (name != null) {
        stringResource(R.string.contacts_path_edit_hop_with_name, index + 1, total, name)
    } else {
        stringResource(R.string.contacts_path_edit_hop_with_hex, index + 1, total, hop.hashHex)
    }
    ListItem(
        trailingContent = {
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                AppIconButton(
                    icon = AppIcons.MoreVert,
                    contentDescription = stringResource(R.string.android_overflow_menu),
                    onClick = { menuOpen = true },
                )
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    McMenuItem(
                        text = stringResource(R.string.android_path_edit_move_hop_up),
                        leadingIcon = AppIcons.KeyboardArrowUp,
                        enabled = index > 0,
                        onClick = {
                            menuOpen = false
                            onMoveUp()
                        },
                    )
                    McMenuItem(
                        text = stringResource(R.string.android_path_edit_move_hop_down),
                        leadingIcon = AppIcons.KeyboardArrowDown,
                        enabled = index < total - 1,
                        onClick = {
                            menuOpen = false
                            onMoveDown()
                        },
                    )
                    McMenuItem(
                        text = stringResource(R.string.android_path_edit_remove_hop),
                        leadingIcon = AppIcons.Delete,
                        role = McMenuRole.Destructive,
                        onClick = {
                            menuOpen = false
                            onRemove()
                        },
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().heightIn(min = PathEditMetrics.tapTarget),
    ) {
        Column(
            modifier = Modifier.semantics(mergeDescendants = true) {
                contentDescription = spoken
            },
        ) {
            if (name != null) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    hop.hashHex,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    hop.hashHex,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun PathEditingRoutingConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmAlertDialog(
        title = title,
        message = message,
        confirmLabel = confirmLabel,
        dismissLabel = stringResource(R.string.contacts_common_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}
