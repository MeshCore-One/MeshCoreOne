package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.contact.displayName
import one.meshcore.contact.ui.rememberContactServiceErrorText
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.runReportingException
import one.meshcore.textrules.TextRulesPreference
import one.meshcore.textrules.TextRulesStore
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.FormErrorRow
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.preferenceHubSegmentedColors
import one.meshcore.ui.rememberAppHaptics

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BlocksAndFiltersScreen(
    store: TextRulesStore,
    onOpenBlockedContacts: () -> Unit,
    onOpenBlockedSenders: () -> Unit,
    onOpenRecentlyBlocked: () -> Unit,
    onSelectKind: (TextRulesPreference.Kind) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val preference by store.state.collectAsStateWithLifecycle()
    val loading by store.isLoading.collectAsStateWithLifecycle()
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var inventory by remember(store) { mutableStateOf<List<TextRulesPreference.Conversation>>(emptyList()) }
    val blocked by remember(store) { store.recentlyBlocked.catch { emit(emptyList()) } }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val loadFailed = stringResource(R.string.localizable_common_error_failed_to_load)
    LaunchedEffect(store) {
        try {
            inventory = store.conversations()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            errorMessage = loadFailed
        }
    }
    val scope = rememberCoroutineScope()
    val saveFailed = stringResource(R.string.settings_text_rules_save_failed)
    val update: ((TextRulesPreference) -> TextRulesPreference) -> Unit = { change ->
        scope.launch {
            try {
                store.update(change)
                errorMessage = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                errorMessage = saveFailed
            }
        }
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = contentPadding) {
        item {
            val segmentedColors = preferenceHubSegmentedColors()
            PreferenceHubSegmentedSection(title = stringResource(R.string.settings_blocking_header)) {
                SegmentedListItem(
                    onClick = onOpenRecentlyBlocked,
                    shapes = ListItemDefaults.segmentedShapes(index = 0, count = 3),
                    colors = segmentedColors,
                    trailingContent = { Text(blocked.size.toString()) },
                ) {
                    Text(stringResource(R.string.settings_text_rules_archive_title))
                }
                SegmentedListItem(
                    onClick = onOpenBlockedSenders,
                    shapes = ListItemDefaults.segmentedShapes(index = 1, count = 3),
                    colors = segmentedColors,
                    leadingContent = {
                        Icon(painter = painterResource(AppIcons.NoAccounts), contentDescription = null)
                    },
                ) {
                    Text(stringResource(R.string.settings_blocking_channel_senders))
                }
                SegmentedListItem(
                    onClick = onOpenBlockedContacts,
                    shapes = ListItemDefaults.segmentedShapes(index = 2, count = 3),
                    colors = segmentedColors,
                    leadingContent = {
                        Icon(painter = painterResource(AppIcons.DoNotTouch), contentDescription = null)
                    },
                ) {
                    Text(stringResource(R.string.settings_blocking_contacts))
                }
            }
        }
        item { errorMessage?.let { FormErrorRow(it) } }
        item {
            val current = preference
            if (current == null) {
                PreferenceHubCard(title = stringResource(R.string.settings_text_rules_rules)) {
                    Text(
                        stringResource(
                            if (loading) {
                                R.string.settings_text_rules_loading
                            } else {
                                R.string.settings_text_rules_load_failed
                            },
                        ),
                        modifier = Modifier.padding(PreferenceHubCardPadding),
                    )
                    TextButton(onClick = { scope.launch { store.retryLoad() } }, enabled = !loading) {
                        Text(stringResource(R.string.settings_text_rules_retry_accessibility))
                    }
                }
            } else if (current.rules.isEmpty()) {
                PreferenceHubCard(title = stringResource(R.string.settings_text_rules_rules)) {
                    Text(
                        stringResource(R.string.settings_text_rules_empty),
                        Modifier.padding(PreferenceHubCardPadding),
                    )
                }
            } else {
                PreferenceHubSegmentedGroup(title = stringResource(R.string.settings_text_rules_rules)) {
                    current.rules.forEach { rule ->
                        row {
                            ListItem(
                                supportingContent = { Text(textRuleSummary(rule)) },
                                trailingContent = {
                                    AppIconButton(onClick = { update { it.withoutRule(rule.id) } }) {
                                        Icon(
                                            painter = painterResource(AppIcons.Delete),
                                            stringResource(R.string.localizable_common_delete),
                                        )
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            ) { Text(rule.phrase) }
                        }
                    }
                }
            }
        }
        preference?.let { current ->
            item { TextRuleTypesSection(current, inventory, onSelect = onSelectKind, onUpdate = update) }
        }
    }
}

@Composable
private fun TextRuleTypesSection(
    preference: TextRulesPreference,
    inventory: List<TextRulesPreference.Conversation>,
    onSelect: (TextRulesPreference.Kind) -> Unit,
    onUpdate: ((TextRulesPreference) -> TextRulesPreference) -> Unit,
) {
    PreferenceHubSegmentedGroup(title = stringResource(R.string.settings_text_rules_types_header)) {
        TextRulesPreference.Kind.entries.forEach { kind ->
            val selection = preference.selection(kind)
            val enabled = selection != TextRulesPreference.Selection.Off
            row(key = kind.name) {
                SettingsToggleRow(
                    label = textRuleKindTitle(kind),
                    checked = enabled,
                    onCheckedChange = { checked ->
                        onUpdate {
                            it.withSelection(
                                kind,
                                if (checked) {
                                    TextRulesPreference.Selection.All
                                } else {
                                    TextRulesPreference.Selection.Off
                                },
                            )
                        }
                    },
                )
            }
            if (enabled) {
                val names = inventory.filter {
                    it.kind == kind && selection.includes(it.key)
                }.map { it.name }
                row(key = "${kind.name}_select") {
                    val label = stringResource(
                        R.string.settings_text_rules_selection_accessibility_chats,
                        textRuleKindTitle(kind),
                    )
                    ListItem(
                        supportingContent = {
                            Text(
                                if (selection == TextRulesPreference.Selection.All) {
                                    stringResource(R.string.settings_text_rules_selection_all)
                                } else {
                                    when (names.size) {
                                        0 -> stringResource(R.string.settings_text_rules_selection_none)
                                        1, 2 -> names.joinToString(", ")
                                        else -> stringResource(
                                            R.string.settings_text_rules_selection_count,
                                            names.size,
                                        )
                                    }
                                },
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier
                            .clickable { onSelect(kind) }
                            .semantics { contentDescription = label },
                    ) { Text(stringResource(R.string.settings_chat_settings_title)) }
                }
            }
        }
    }
    PreferenceHubFooter(stringResource(R.string.settings_text_rules_types_footer))
}

@Composable
fun NewTextRuleDialog(store: TextRulesStore, onDismiss: () -> Unit) {
    var phrase by rememberSaveable { mutableStateOf("") }
    var field by rememberSaveable { mutableStateOf(TextRulesPreference.Rule.LookIn.MESSAGE) }
    var match by rememberSaveable { mutableStateOf(TextRulesPreference.Rule.Match.CONTAINS) }
    var saving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val saveFailed = stringResource(R.string.settings_text_rules_save_failed)
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.settings_text_rules_new_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = phrase,
                    onValueChange = { phrase = it },
                    enabled = !saving,
                    label = { Text(stringResource(R.string.settings_text_rules_new_phrase)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextRuleChoice(
                    stringResource(R.string.settings_text_rules_new_look_in),
                    field,
                    TextRulesPreference.Rule.LookIn.entries,
                    { textRuleFieldTitle(it) },
                    !saving,
                ) { field = it }
                TextRuleChoice(
                    stringResource(R.string.settings_text_rules_new_match),
                    match,
                    TextRulesPreference.Rule.Match.entries,
                    { textRuleMatchTitle(it, field) },
                    !saving,
                ) { match = it }
                Text(textRuleExplanation(field, match))
                errorMessage?.let { FormErrorRow(it) }
            }
        },
        confirmButton = {
            TextButton(enabled = phrase.isNotBlank() && !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        val rule = TextRulesPreference.Rule(Uuid.random(), phrase.trim(), field, match)
                        store.update { it.withRule(rule) }
                        onDismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        errorMessage = saveFailed
                    } finally {
                        saving = false
                    }
                }
            }) { Text(stringResource(R.string.contacts_add_add)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}

@Composable
private fun <T> TextRuleChoice(
    label: String,
    selected: T,
    values: List<T>,
    title: @Composable (T) -> String,
    enabled: Boolean,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        TextButton(onClick = { expanded = true }, enabled = enabled) { Text("$label: ${title(selected)}") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            values.forEach { value ->
                McMenuItem(text = title(value), selected = value == selected, onClick = {
                    expanded = false
                    onSelect(value)
                })
            }
        }
    }
}

@Composable
private fun textRuleExplanation(field: TextRulesPreference.Rule.LookIn, match: TextRulesPreference.Rule.Match): String {
    val contains = match == TextRulesPreference.Rule.Match.CONTAINS
    return stringResource(
        when (field) {
            TextRulesPreference.Rule.LookIn.MESSAGE -> if (contains) {
                R.string.settings_text_rules_new_contains_message_footer
            } else {
                R.string.settings_text_rules_new_whole_message_footer
            }
            TextRulesPreference.Rule.LookIn.SENDER -> if (contains) {
                R.string.settings_text_rules_new_contains_sender_footer
            } else {
                R.string.settings_text_rules_new_whole_name_footer
            }
            TextRulesPreference.Rule.LookIn.MESSAGE_OR_SENDER -> if (contains) {
                R.string.settings_text_rules_new_contains_message_or_sender_footer
            } else {
                R.string.settings_text_rules_new_whole_message_or_sender_footer
            }
        },
    )
}

@Composable
internal fun TextRuleChatsScreen(
    store: TextRulesStore,
    kind: TextRulesPreference.Kind,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val preference by store.state.collectAsStateWithLifecycle()
    var inventory by remember { mutableStateOf<List<TextRulesPreference.Conversation>>(emptyList()) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val failed = stringResource(R.string.settings_text_rules_save_failed)
    val loadFailed = stringResource(R.string.localizable_common_error_failed_to_load)
    LaunchedEffect(store, kind) {
        try {
            inventory = store.conversations(kind)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            errorMessage = loadFailed
        }
    }
    val selection = preference?.selection(kind) ?: TextRulesPreference.Selection.Off
    val update: (TextRulesPreference.Key?) -> Unit = { key ->
        scope.launch {
            try {
                store.update { current ->
                    val existing = current.selection(kind)
                    if (existing == TextRulesPreference.Selection.Off) {
                        current
                    } else {
                        val next = if (key == null) {
                            TextRulesPreference.Selection.All
                        } else {
                            val keys = if (existing ==
                                TextRulesPreference.Selection.All
                            ) {
                                inventory.map { it.key }.toSet()
                            } else {
                                (existing as TextRulesPreference.Selection.Fixed).keys
                            }
                            TextRulesPreference.Selection.Fixed(if (key in keys) keys - key else keys + key)
                        }
                        current.withSelection(kind, next)
                    }
                }
                errorMessage = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                errorMessage = failed
            }
        }
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = contentPadding) {
        item { errorMessage?.let { FormErrorRow(it) } }
        item {
            TextRuleChatRow(
                stringResource(R.string.settings_text_rules_selection_all),
                null,
                selection == TextRulesPreference.Selection.All,
                selection != TextRulesPreference.Selection.Off,
            ) { update(null) }
        }
        items(
            inventory,
            key = { "${it.key.radioId}:${it.key.conversationId}" },
            contentType = { "text_rule_chat" },
        ) { conversation ->
            TextRuleChatRow(
                conversation.name,
                conversation.radioName,
                selection == TextRulesPreference.Selection.All ||
                    (selection as? TextRulesPreference.Selection.Fixed)?.keys?.contains(conversation.key) == true,
                selection != TextRulesPreference.Selection.Off,
            ) { update(conversation.key) }
        }
        item { PreferenceHubFooter(stringResource(R.string.settings_text_rules_selection_footer)) }
    }
}

@Composable
private fun TextRuleChatRow(title: String, radio: String?, selected: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    ListItem(
        supportingContent = radio?.let { { Text(it) } },
        trailingContent = { Checkbox(checked = selected, onCheckedChange = null, enabled = enabled) },
        modifier = Modifier.toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = {
            onToggle()
        }),
    ) { Text(title) }
}

internal data class ContactFlagPickerStrings(
    val searchPrompt: String,
    val favoritesOnlyLabel: String,
    val applyLabel: String,
    val noResultsTitle: String,
    val noResultsDescriptionTemplate: String,
    val noFavoritesTitle: String,
    val noFavoritesDescriptionTemplate: String,
    val noContactsTitle: String,
    val noContactsDescription: String,
)

@Suppress("LongParameterList")
@Composable
internal fun ContactFlagPickerContent(
    loadKey: Any?,
    disconnected: Boolean,
    connectionReady: Boolean,
    strings: ContactFlagPickerStrings,
    disableSearchWhileApplying: Boolean,
    distinctFavoritesIcon: Boolean,
    loadSelection: suspend () -> Pair<List<ContactDto>, Set<Uuid>>,
    filterContacts: (List<ContactDto>, String, Boolean) -> List<ContactDto>,
    applyChanges: suspend (
        contacts: List<ContactDto>,
        initial: Set<Uuid>,
        pending: Set<Uuid>,
        onAccepted: (Uuid, Boolean) -> Unit,
    ) -> Set<Uuid>?,
    modifier: Modifier = Modifier,
) {
    var contacts by remember(loadKey) { mutableStateOf<List<ContactDto>>(emptyList()) }
    var initialSelected by remember(loadKey) { mutableStateOf<Set<Uuid>>(emptySet()) }
    var pendingSelected by remember(loadKey) { mutableStateOf<Set<Uuid>>(emptySet()) }
    var loaded by remember(loadKey) { mutableStateOf(false) }
    var isApplying by remember(loadKey) { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var searchText by rememberSaveable { mutableStateOf("") }
    var favoritesOnly by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val contactErrorText = rememberContactServiceErrorText()
    val reportError: (Exception) -> Unit = { errorMessage = contactErrorText(it) }

    LaunchedEffect(loadKey) {
        loaded = false
        runReportingException(onFailure = reportError) {
            val (all, selected) = loadSelection()
            contacts = all
            initialSelected = selected
            pendingSelected = selected
        }
        loaded = true
    }

    val filtered = remember(contacts, searchText, favoritesOnly) {
        filterContacts(contacts, searchText, favoritesOnly)
    }
    val canApply = connectionReady && loaded && !disconnected && !isApplying && pendingSelected != initialSelected

    Column(modifier.fillMaxSize()) {
        AppSearchField(
            value = searchText,
            onValueChange = { if (!disableSearchWhileApplying || !isApplying) searchText = it },
            placeholder = strings.searchPrompt,
        )
        PreferenceHubSegmentedGroup {
            row {
                SettingsToggleRow(
                    label = strings.favoritesOnlyLabel,
                    checked = favoritesOnly,
                    onCheckedChange = { favoritesOnly = it },
                    enabled = !isApplying,
                )
            }
        }
        when {
            !loaded -> Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
            disconnected || filtered.isEmpty() -> ContactFlagPickerEmpty(
                disconnected = disconnected,
                searchText = searchText,
                favoritesOnly = favoritesOnly,
                distinctFavoritesIcon = distinctFavoritesIcon,
                strings = strings,
                modifier = Modifier.weight(1f),
            )
            else -> LazyColumn(modifier = Modifier.weight(1f)) {
                items(filtered, key = { it.id.value }, contentType = { "trusted_contact" }) { contact ->
                    val selected = contact.id in pendingSelected
                    TrustedContactChoiceRow(
                        name = contact.displayName,
                        selected = selected,
                        enabled = !isApplying,
                        onToggle = { next ->
                            pendingSelected = if (next) pendingSelected + contact.id else pendingSelected - contact.id
                        },
                    )
                }
            }
        }
        Button(
            onClick = {
                isApplying = true
                errorMessage = null
                scope.launch {
                    try {
                        runReportingException(onFailure = reportError) {
                            val updated = applyChanges(contacts, initialSelected, pendingSelected) { id, granted ->
                                initialSelected = if (granted) initialSelected + id else initialSelected - id
                            }
                            if (updated != null) {
                                initialSelected = updated
                                pendingSelected = updated
                                haptics.success()
                            }
                        }
                    } finally {
                        isApplying = false
                    }
                }
            },
            enabled = canApply,
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        ) {
            if (isApplying) FilledButtonProgress()
            Text(strings.applyLabel)
        }
    }
    errorMessage?.let { ThreadErrorDialog(message = it, onDismiss = { errorMessage = null }) }
}

@Composable
internal fun TrustedContactChoiceRow(
    name: String,
    selected: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    ListItem(
        leadingContent = {
            Checkbox(
                checked = selected,
                onCheckedChange = null,
                enabled = enabled,
            )
        },
        modifier = modifier
            .fillMaxWidth()
            .toggleable(
                value = selected,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onToggle,
            ),
    ) {
        Text(
            text = name,
            color = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurface),
        )
    }
}

@Composable
private fun ContactFlagPickerEmpty(
    disconnected: Boolean,
    searchText: String,
    favoritesOnly: Boolean,
    distinctFavoritesIcon: Boolean,
    strings: ContactFlagPickerStrings,
    modifier: Modifier = Modifier,
) {
    val (title, body, icon) = emptyStatePresentation(
        disconnected = disconnected,
        searchText = searchText,
        favoritesOnly = favoritesOnly,
        distinctFavoritesIcon = distinctFavoritesIcon,
        strings = strings,
        disconnectedCopy = stringResource(R.string.localizable_common_status_disconnected) to
            stringResource(R.string.contacts_add_error_not_connected),
    )
    Column(
        modifier = modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun emptyStatePresentation(
    disconnected: Boolean,
    searchText: String,
    favoritesOnly: Boolean,
    distinctFavoritesIcon: Boolean,
    strings: ContactFlagPickerStrings,
    disconnectedCopy: Pair<String, String>,
): Triple<String, String, Int> = when {
    disconnected -> Triple(disconnectedCopy.first, disconnectedCopy.second, AppIcons.CellTowerOff)
    searchText.isNotBlank() -> Triple(
        strings.noResultsTitle,
        formatTemplate(strings.noResultsDescriptionTemplate, listOf(searchText)),
        AppIcons.Search,
    )
    favoritesOnly -> Triple(
        strings.noFavoritesTitle,
        formatTemplate(strings.noFavoritesDescriptionTemplate, listOf(searchText)),
        if (distinctFavoritesIcon) AppIcons.StarSlash else AppIcons.Search,
    )
    else -> Triple(strings.noContactsTitle, strings.noContactsDescription, AppIcons.GroupOff)
}
