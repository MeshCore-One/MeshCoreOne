@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package one.meshcore.quickreplies.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.quickreplies.QuickRepliesState
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.quickreplies.QuickReplyPathSeparator
import one.meshcore.quickreplies.QuickReplyResolver
import one.meshcore.quickreplies.QuickReplyTemplate
import one.meshcore.quickreplies.QuickReplyTemplateKind
import one.meshcore.quickreplies.QuickReplyTextCodec
import one.meshcore.quickreplies.QuickReplyToken
import one.meshcore.quickreplies.QuickReplyZeroHopStyle
import one.meshcore.settings.ui.SettingsToggleRow
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.appOutlinedTextFieldColors
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.ConfirmIconButton
import one.meshcore.ui.preferenceHubScroll
import java.util.Locale

private sealed interface QuickReplyEditorTarget {
    data class Create(val kind: QuickReplyTemplateKind) : QuickReplyEditorTarget

    data class Edit(val template: QuickReplyTemplate) : QuickReplyEditorTarget
}

@Composable
fun QuickRepliesSettingsContent(store: QuickRepliesStore, modifier: Modifier = Modifier) {
    val state by store.state.collectAsStateWithLifecycle()
    QuickRepliesSettingsBody(
        state = state,
        onAdd = store::add,
        onUpdate = store::update,
        onDelete = store::delete,
        onMove = store::move,
        onSeparatorChange = { separator -> store.updatePathFormat { it.copy(separator = separator) } },
        onUppercaseHexChange = { uppercase -> store.updatePathFormat { it.copy(uppercaseHex = uppercase) } },
        onZeroHopStyleChange = { style -> store.updatePathFormat { it.copy(zeroHopStyle = style) } },
        onRestoreDefaults = store::restoreDefaults,
        modifier = modifier,
    )
}

@Composable
fun QuickRepliesSettingsSheet(store: QuickRepliesStore, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            AppNestedTopBar(
                title = stringResource(R.string.settings_quick_replies_title),
                onClose = { sheetDismiss.dismiss() },
                closeContentDescription = stringResource(R.string.localizable_common_done),
                windowInsets = WindowInsets(0),
            )
            QuickRepliesSettingsContent(
                store = store,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

@Composable
internal fun QuickRepliesSettingsBody(
    state: QuickRepliesState,
    onAdd: (QuickReplyTemplate) -> Unit,
    onUpdate: (QuickReplyTemplate) -> Unit,
    onDelete: (Uuid) -> Unit,
    onMove: (fromIndex: Int, toIndex: Int, kind: QuickReplyTemplateKind) -> Unit,
    onSeparatorChange: (QuickReplyPathSeparator) -> Unit,
    onUppercaseHexChange: (Boolean) -> Unit,
    onZeroHopStyleChange: (QuickReplyZeroHopStyle) -> Unit,
    onRestoreDefaults: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var editorTarget by remember { mutableStateOf<QuickReplyEditorTarget?>(null) }
    var showRestoreDialog by remember { mutableStateOf(false) }

    Column(modifier.preferenceHubScroll()) {
        TemplateSection(
            title = stringResource(R.string.settings_quick_replies_message_replies_header),
            footer = stringResource(R.string.settings_quick_replies_message_replies_footer),
            addLabel = stringResource(R.string.settings_quick_replies_message_replies_add_button),
            templates = state.messageReplyTemplates,
            state = state,
            kind = QuickReplyTemplateKind.MESSAGE_REPLY,
            onEdit = { editorTarget = QuickReplyEditorTarget.Edit(it) },
            onMove = { from, to -> onMove(from, to, QuickReplyTemplateKind.MESSAGE_REPLY) },
            onAdd = { editorTarget = QuickReplyEditorTarget.Create(QuickReplyTemplateKind.MESSAGE_REPLY) },
        )

        TemplateSection(
            title = stringResource(R.string.settings_quick_replies_quick_messages_header),
            footer = stringResource(R.string.settings_quick_replies_quick_messages_footer),
            addLabel = stringResource(R.string.settings_quick_replies_quick_messages_add_button),
            templates = state.standaloneTemplates,
            state = state,
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            onEdit = { editorTarget = QuickReplyEditorTarget.Edit(it) },
            onMove = { from, to -> onMove(from, to, QuickReplyTemplateKind.QUICK_MESSAGE) },
            onAdd = { editorTarget = QuickReplyEditorTarget.Create(QuickReplyTemplateKind.QUICK_MESSAGE) },
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
        )

        PathFormatSection(
            state = state,
            onSeparatorChange = onSeparatorChange,
            onUppercaseHexChange = onUppercaseHexChange,
            onZeroHopStyleChange = onZeroHopStyleChange,
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
        )

        PreferenceHubSegmentedGroup(modifier = Modifier.padding(top = PreferenceHubSectionGap)) {
            row {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showRestoreDialog = true },
                ) {
                    Text(
                        text = stringResource(R.string.settings_quick_replies_restore_defaults_button),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }

    editorTarget?.let { target ->
        val (kind, existing) = when (target) {
            is QuickReplyEditorTarget.Create -> target.kind to null
            is QuickReplyEditorTarget.Edit -> target.template.kind to target.template
        }
        QuickReplyEditorDialog(
            kind = kind,
            template = existing,
            pathFormat = state.pathFormat,
            onSave = { saved ->
                if (existing != null) onUpdate(saved) else onAdd(saved)
                editorTarget = null
            },
            onDelete = existing?.let { current ->
                {
                    onDelete(current.id)
                    editorTarget = null
                }
            },
            onDismiss = { editorTarget = null },
        )
    }

    if (showRestoreDialog) {
        AlertDialog(
            onDismissRequest = { showRestoreDialog = false },
            title = { Text(stringResource(R.string.settings_quick_replies_restore_defaults_title)) },
            text = { Text(stringResource(R.string.settings_quick_replies_restore_defaults_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestoreDialog = false
                        onRestoreDefaults()
                    },
                ) {
                    Text(
                        text = stringResource(R.string.settings_quick_replies_restore_defaults_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreDialog = false }) {
                    Text(stringResource(R.string.localizable_common_cancel))
                }
            },
        )
    }
}

@Composable
private fun TemplateSection(
    title: String,
    footer: String,
    addLabel: String,
    templates: List<QuickReplyTemplate>,
    state: QuickRepliesState,
    kind: QuickReplyTemplateKind,
    onEdit: (QuickReplyTemplate) -> Unit,
    onMove: (Int, Int) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PreferenceHubSegmentedGroup(modifier = modifier, title = title) {
        templates.forEachIndexed { index, template ->
            row(key = template.id.value) {
                val sample = if (template.hasContextTokens) {
                    QuickReplyResolver.resolve(
                        template = template,
                        context = QuickReplyDisplay.sampleContext(kind),
                        format = state.pathFormat,
                    )
                } else {
                    null
                }
                ListItem(
                    supportingContent = sample?.let { preview ->
                        {
                            Text(
                                text = preview,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    trailingContent = if (templates.size > 1) {
                        {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                AppIconButton(
                                    icon = AppIcons.KeyboardArrowUp,
                                    contentDescription = stringResource(R.string.chats_mcoimg_move_up),
                                    enabled = index > 0,
                                    onClick = { onMove(index, index - 1) },
                                )
                                AppIconButton(
                                    icon = AppIcons.KeyboardArrowDown,
                                    contentDescription = stringResource(R.string.chats_mcoimg_move_down),
                                    enabled = index < templates.lastIndex,
                                    onClick = { onMove(index, index + 1) },
                                )
                            }
                        }
                    } else {
                        null
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onEdit(template) },
                ) {
                    Text(text = QuickReplyDisplay.annotatedTemplate(template.segments))
                }
            }
        }
        row(key = "add-${kind.rawValue}") {
            ListItem(
                leadingContent = {
                    Icon(
                        painter = painterResource(AppIcons.AddCircleFill),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onAdd),
            ) {
                Text(
                    text = addLabel,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
    PreferenceHubFooter(footer)
}

@Composable
private fun PathFormatSection(
    state: QuickRepliesState,
    onSeparatorChange: (QuickReplyPathSeparator) -> Unit,
    onUppercaseHexChange: (Boolean) -> Unit,
    onZeroHopStyleChange: (QuickReplyZeroHopStyle) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showSeparatorMenu by remember { mutableStateOf(false) }
    var showZeroHopMenu by remember { mutableStateOf(false) }

    PreferenceHubSegmentedGroup(
        modifier = modifier,
        title = stringResource(R.string.settings_quick_replies_path_format_header),
    ) {
        row {
            Box(Modifier.fillMaxWidth()) {
                ListItem(
                    trailingContent = {
                        Text(
                            text = separatorOptionLabel(state.pathFormat.separator, state.pathFormat.uppercaseHex),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showSeparatorMenu = true },
                ) {
                    Text(stringResource(R.string.settings_quick_replies_path_format_separator_label))
                }
                DropdownMenu(
                    expanded = showSeparatorMenu,
                    onDismissRequest = { showSeparatorMenu = false },
                ) {
                    for (option in QuickReplyPathSeparator.entries) {
                        DropdownMenuItem(
                            text = { Text(separatorOptionLabel(option, state.pathFormat.uppercaseHex)) },
                            trailingIcon = if (option == state.pathFormat.separator) {
                                {
                                    Icon(
                                        painter = painterResource(AppIcons.Check),
                                        contentDescription = null,
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                showSeparatorMenu = false
                                onSeparatorChange(option)
                            },
                        )
                    }
                }
            }
        }
        row {
            SettingsToggleRow(
                label = stringResource(R.string.settings_quick_replies_path_format_uppercase_hex),
                checked = state.pathFormat.uppercaseHex,
                onCheckedChange = onUppercaseHexChange,
            )
        }
        row {
            Box(Modifier.fillMaxWidth()) {
                ListItem(
                    trailingContent = {
                        Text(
                            text = zeroHopLabel(state.pathFormat.zeroHopStyle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showZeroHopMenu = true },
                ) {
                    Text(stringResource(R.string.settings_quick_replies_path_format_zero_hop_label))
                }
                DropdownMenu(
                    expanded = showZeroHopMenu,
                    onDismissRequest = { showZeroHopMenu = false },
                ) {
                    for (option in QuickReplyZeroHopStyle.entries) {
                        DropdownMenuItem(
                            text = { Text(zeroHopLabel(option)) },
                            trailingIcon = if (option == state.pathFormat.zeroHopStyle) {
                                {
                                    Icon(
                                        painter = painterResource(AppIcons.Check),
                                        contentDescription = null,
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                showZeroHopMenu = false
                                onZeroHopStyleChange(option)
                            },
                        )
                    }
                }
            }
        }
    }
    PreferenceHubFooter(stringResource(R.string.settings_quick_replies_path_format_footer))
}

@Composable
private fun separatorOptionLabel(separator: QuickReplyPathSeparator, uppercaseHex: Boolean): String {
    val raw = when (separator) {
        QuickReplyPathSeparator.COMMA -> stringResource(R.string.settings_quick_replies_path_format_separator_comma)
        QuickReplyPathSeparator.ARROW -> stringResource(R.string.settings_quick_replies_path_format_separator_arrow)
        QuickReplyPathSeparator.SPACE -> stringResource(R.string.settings_quick_replies_path_format_separator_space)
    }
    return if (uppercaseHex) raw else raw.lowercase(Locale.ROOT)
}

@Composable
private fun zeroHopLabel(style: QuickReplyZeroHopStyle): String = when (style) {
    QuickReplyZeroHopStyle.DIRECT -> stringResource(R.string.settings_quick_replies_path_format_zero_hop_direct)
    QuickReplyZeroHopStyle.ZERO_HOP -> stringResource(R.string.settings_quick_replies_path_format_zero_hop_zero_hop)
}

@Composable
fun QuickReplyEditorDialog(
    kind: QuickReplyTemplateKind,
    template: QuickReplyTemplate?,
    pathFormat: one.meshcore.quickreplies.QuickReplyPathFormat,
    onSave: (QuickReplyTemplate) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val initialText = remember(template) {
        template?.let { QuickReplyTextCodec.formatForEditor(it.segments) }.orEmpty()
    }
    var fieldValue by remember(template) { mutableStateOf(initialQuickReplyTextFieldValue(initialText)) }
    val allowedTokens = remember(kind) { QuickReplyToken.availableTokens(kind) }
    val parsedSegments = remember(fieldValue.text, allowedTokens) {
        QuickReplyTextCodec.parse(fieldValue.text, allowedTokens = allowedTokens)
    }
    val draftTemplate = remember(template, kind, parsedSegments) {
        QuickReplyTemplate(
            id = template?.id ?: Uuid.random(),
            kind = kind,
            segments = parsedSegments,
        )
    }
    val canSave = !draftTemplate.isEmpty
    val previewSample = remember(draftTemplate, pathFormat) {
        if (!draftTemplate.hasContextTokens || draftTemplate.isEmpty) {
            null
        } else {
            QuickReplyResolver.resolve(
                template = draftTemplate,
                context = QuickReplyDisplay.sampleContext(kind),
                format = pathFormat,
            )
        }
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(template == null) {
        if (template == null) {
            focusRequester.requestFocus()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            topBar = {
                AppNestedTopBar(
                    title = editorTitle(kind, isNew = template == null),
                    onClose = onDismiss,
                    actions = {
                        ConfirmIconButton(
                            onClick = {
                                if (canSave) onSave(draftTemplate)
                            },
                            enabled = canSave,
                        )
                    },
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = EDITOR_VERTICAL_PADDING),
            ) {
                PreferenceHubCard(title = stringResource(R.string.settings_quick_replies_editor_message_header)) {
                    Column(
                        modifier = Modifier.padding(PreferenceHubCardPadding),
                        verticalArrangement = Arrangement.spacedBy(EDITOR_INNER_GAP),
                    ) {
                        OutlinedTextField(
                            value = fieldValue,
                            onValueChange = { next ->
                                fieldValue = sanitizeQuickReplyTextFieldValue(next)
                            },
                            placeholder = { Text(editorPlaceholder(kind)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester),
                            minLines = EDITOR_MIN_LINES,
                            colors = appOutlinedTextFieldColors(),
                        )
                        TokenChipRail(
                            kind = kind,
                            onInsertToken = { token ->
                                fieldValue = insertQuickReplyToken(fieldValue, token.placeholder)
                            },
                        )
                    }
                }
                if (previewSample != null) {
                    PreferenceHubFooter(
                        stringResource(R.string.settings_quick_replies_editor_preview_sample, previewSample),
                    )
                }
                if (onDelete != null) {
                    PreferenceHubSegmentedGroup(modifier = Modifier.padding(top = PreferenceHubSectionGap)) {
                        row {
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.Button, onClick = onDelete),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (kind == QuickReplyTemplateKind.MESSAGE_REPLY) {
                                            R.string.settings_quick_replies_editor_delete_reply_button
                                        } else {
                                            R.string.settings_quick_replies_editor_delete_quick_message_button
                                        },
                                    ),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TokenChipRail(kind: QuickReplyTemplateKind, onInsertToken: (QuickReplyToken) -> Unit) {
    val groups = remember(kind) { QuickReplyDisplay.tokenGroups(kind) }
    Column(verticalArrangement = Arrangement.spacedBy(CHIP_RAIL_LABEL_GAP)) {
        Text(
            text = stringResource(R.string.settings_quick_replies_editor_insert_variable),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { heading() },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(CHIP_SPACING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            groups.forEachIndexed { index, group ->
                if (index > 0) {
                    VerticalDivider(modifier = Modifier.height(GROUP_DIVIDER_HEIGHT))
                }
                for (token in group) {
                    SuggestionChip(
                        onClick = { onInsertToken(token) },
                        label = { Text(stringResource(token.displayNameRes())) },
                    )
                }
            }
        }
    }
}

@Composable
private fun editorTitle(kind: QuickReplyTemplateKind, isNew: Boolean): String = stringResource(
    when (kind) {
        QuickReplyTemplateKind.MESSAGE_REPLY ->
            if (isNew) {
                R.string.settings_quick_replies_editor_new_title
            } else {
                R.string.settings_quick_replies_editor_edit_title
            }
        QuickReplyTemplateKind.QUICK_MESSAGE ->
            if (isNew) {
                R.string.settings_quick_replies_editor_new_quick_message_title
            } else {
                R.string.settings_quick_replies_editor_edit_quick_message_title
            }
    },
)

@Composable
private fun editorPlaceholder(kind: QuickReplyTemplateKind): String = stringResource(
    when (kind) {
        QuickReplyTemplateKind.MESSAGE_REPLY -> R.string.settings_quick_replies_editor_placeholder
        QuickReplyTemplateKind.QUICK_MESSAGE -> R.string.settings_quick_replies_editor_quick_message_placeholder
    },
)

private val EDITOR_VERTICAL_PADDING = 8.dp
private val EDITOR_INNER_GAP = 12.dp
private val CHIP_RAIL_LABEL_GAP = 6.dp
private val CHIP_SPACING = 8.dp
private val GROUP_DIVIDER_HEIGHT = 20.dp
private const val EDITOR_MIN_LINES = 3
