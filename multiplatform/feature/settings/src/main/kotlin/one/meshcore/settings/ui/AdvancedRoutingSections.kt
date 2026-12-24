package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import one.meshcore.channel.RegionDiscoverUiResult
import one.meshcore.chat.DMSendBudget
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.contact.AutoAddMode
import one.meshcore.contact.shouldShowStaleCleanupLastRun
import one.meshcore.core.resources.R
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.RemoteFloodFallback
import one.meshcore.runReportingException
import one.meshcore.settings.NodesAutoAddDraft
import one.meshcore.settings.NodesAutoAddSnapshot
import one.meshcore.settings.advancedSettingsCanApply
import one.meshcore.settings.settingsModified
import one.meshcore.settings.toDraft
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedRadioRow
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.namedRelativeLabel
import one.meshcore.ui.radioConnectionHint

@Composable
fun DefaultFloodScopeSection(
    knownRegions: () -> List<String>,
    currentScopeName: String?,
    enabled: Boolean,
    onApply: suspend (String?) -> Unit,
    onDiscover: suspend () -> RegionDiscoverUiResult,
    discoverMessage: suspend (RegionDiscoverUiResult) -> String?,
    onManageRegions: () -> Unit,
    onMaxRetriesExceeded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val settingsErrorText = rememberSettingsErrorText()
    val retryAlert = rememberRetryAlertState()
    val scope = rememberCoroutineScope()
    var isApplying by remember { mutableStateOf(false) }
    var isDiscovering by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val discovering = isDiscovering
    val regions = knownRegions()
    val sortedRegions = remember(regions) { regions.sorted() }

    val writeHost = remember(retryAlert, settingsErrorText, onMaxRetriesExceeded) {
        SettingsWriteHost(retryAlert, { errorMessage = it }, settingsErrorText, onMaxRetriesExceeded)
    }

    fun apply(name: String?) {
        scope.launchSettingsWrite(
            callbacks = writeHost,
            inFlight = isApplying,
            onBusy = { isApplying = it },
            beforeStart = { statusMessage = null },
            onRetry = { apply(name) },
        ) {
            onApply(name)
        }
    }

    Column(modifier.fillMaxWidth()) {
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.settings_default_flood_scope_header),
            titleEnabled = enabled && !isApplying,
        ) {
            row {
                ScopeRow(
                    title = stringResource(R.string.settings_default_flood_scope_disabled),
                    selected = currentScopeName == null,
                    enabled = enabled && !isApplying,
                    isRadioReady = enabled,
                    onClick = { apply(null) },
                )
            }
            for (region in sortedRegions) {
                row(key = region) {
                    ScopeRow(
                        title = region,
                        selected = currentScopeName == region,
                        enabled = enabled && !isApplying,
                        isRadioReady = enabled,
                        onClick = { apply(region) },
                    )
                }
            }

            if (discovering || statusMessage != null) {
                row {
                    RegionDiscoverStatusRow(
                        isDiscovering = discovering,
                        statusMessage = statusMessage,
                        contentEnabled = enabled && !isApplying,
                    )
                }
            }

            row {
                val discoverEnabled = enabled && !discovering && !isApplying
                val discoverColor = floodHeadlineColor(discoverEnabled)
                ListItem(
                    leadingContent = {
                        if (discoverEnabled) {
                            Icon(painter = painterResource(AppIcons.CellTower), contentDescription = null)
                        } else {
                            Icon(
                                painter = painterResource(AppIcons.CellTower),
                                contentDescription = null,
                                tint = discoverColor,
                            )
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .radioConnectionHint(enabled)
                        .clickable(enabled = discoverEnabled) {
                            isDiscovering = true
                            statusMessage = null
                            scope.launch {
                                try {
                                    runReportingException(
                                        onFailure = { errorMessage = settingsErrorText(it) },
                                    ) {
                                        statusMessage = discoverMessage(onDiscover())
                                    }
                                } finally {
                                    isDiscovering = false
                                }
                            }
                        },
                ) {
                    Text(
                        text = stringResource(R.string.chats_channel_info_region_discover),
                        color = discoverColor,
                    )
                }
            }
            row {
                val manageLabelColor = floodHeadlineColor(enabled && !isApplying)
                ListItem(
                    leadingContent = {
                        if (enabled) {
                            Icon(
                                painter = painterResource(AppIcons.ListAlt),
                                contentDescription = null,
                                modifier = Modifier.alpha(manageLabelColor.alpha),
                            )
                        } else {
                            Icon(
                                painter = painterResource(AppIcons.ListAlt),
                                contentDescription = null,
                                tint = manageLabelColor,
                            )
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .radioConnectionHint(enabled)
                        .clickable(enabled = enabled && !isApplying, onClick = onManageRegions),
                ) {
                    Text(
                        text = stringResource(R.string.chats_channel_info_region_manage_regions),
                        color = manageLabelColor,
                    )
                }
            }
        }

        PreferenceHubFooter(
            stringResource(R.string.settings_default_flood_scope_footer),
            enabled = enabled && !isApplying,
        )
    }
    SettingsWriteFeedback(retryAlert, errorMessage) { errorMessage = null }
}

@Composable
private fun floodHeadlineColor(enabled: Boolean) = if (enabled) {
    MaterialTheme.colorScheme.onSurface
} else {
    MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
}

@Composable
private fun ScopeRow(title: String, selected: Boolean, enabled: Boolean, isRadioReady: Boolean, onClick: () -> Unit) {
    ListItem(
        leadingContent = {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .radioConnectionHint(isRadioReady)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            ),
    ) { Text(text = title, color = floodHeadlineColor(enabled)) }
}

private val MAX_HOPS_ADDITIONAL_RANGE = 2..6

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun NodesAutoAddSection(
    snapshot: NodesAutoAddSnapshot,
    isDeviceConnected: Boolean,
    onApply: suspend (NodesAutoAddDraft) -> Unit,
    onMaxRetriesExceeded: () -> Unit,
) {
    val settingsErrorText = rememberSettingsErrorText()
    val scope = rememberCoroutineScope()
    val initial = remember(snapshot) { snapshot.toDraft() }
    var draft by remember(snapshot) { mutableStateOf(initial) }
    var isApplying by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var appliedOk by remember { mutableStateOf(false) }
    val retryAlert = rememberRetryAlertState()

    fun applyDraft(value: NodesAutoAddDraft) {
        launchNodesAutoAdd(
            scope,
            NodesAutoAddApply(
                draft = value,
                onApply = onApply,
                onApplying = { isApplying = it },
                onError = { errorMessage = it },
                onApplied = { appliedOk = it },
                settingsErrorText = settingsErrorText,
                retryAlert = retryAlert,
                onMaxRetriesExceeded = onMaxRetriesExceeded,
            ),
        )
    }

    val modeDescription = when (draft.mode) {
        AutoAddMode.MANUAL -> stringResource(R.string.settings_nodes_auto_add_mode_manual_description)
        AutoAddMode.SELECTED_TYPES ->
            stringResource(R.string.settings_nodes_auto_add_mode_selected_types_description)
        AutoAddMode.ALL -> stringResource(R.string.settings_nodes_auto_add_mode_all_description)
    }

    val autoAddModes = if (snapshot.supportsAutoAddConfig) {
        listOf(AutoAddMode.MANUAL, AutoAddMode.SELECTED_TYPES, AutoAddMode.ALL)
    } else {
        listOf(AutoAddMode.MANUAL, AutoAddMode.ALL)
    }
    PreferenceHubSegmentedSection(
        title = stringResource(R.string.settings_nodes_auto_add_mode),
        modifier = Modifier.padding(top = 24.dp),
        titleEnabled = isDeviceConnected && !isApplying,
        contentModifier = Modifier.selectableGroup(),
    ) {
        autoAddModes.forEachIndexed { index, mode ->
            PreferenceHubSegmentedRadioRow(
                label = autoAddModeLabel(mode),
                selected = draft.mode == mode,
                shapes = ListItemDefaults.segmentedShapes(index = index, count = autoAddModes.size),
                enabled = isDeviceConnected && !isApplying,
                onSelect = {
                    draft = draft.copy(mode = mode)
                    appliedOk = false
                },
            )
        }
    }

    NodesAutoAddTypeToggles(
        snapshot = snapshot,
        draft = draft,
        isApplying = isApplying,
        isDeviceConnected = isDeviceConnected,
        onDraftChange = { updated ->
            draft = updated
            appliedOk = false
        },
    )

    val showHopLimitFooter = NodesAutoAddMaxHops(
        snapshot = snapshot,
        draft = draft,
        isApplying = isApplying,
        isDeviceConnected = isDeviceConnected,
        onDraftChange = { updated ->
            draft = updated
            appliedOk = false
        },
    )

    if (snapshot.supportsAutoAddConfig) {
        PreferenceHubSegmentedGroup {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_nodes_overwrite_oldest),
                    supporting = stringResource(R.string.settings_nodes_overwrite_oldest_description),
                    checked = draft.overwriteOldest,
                    enabled = isDeviceConnected && !isApplying,
                    isRadioReady = isDeviceConnected,
                    onCheckedChange = {
                        draft = draft.copy(overwriteOldest = it)
                        appliedOk = false
                    },
                )
            }
        }
    }

    Button(
        onClick = { applyDraft(draft) },
        enabled = advancedSettingsCanApply(
            isDeviceConnected = isDeviceConnected,
            settingsModified = snapshot.settingsModified(draft),
            isApplying = isApplying,
            showSuccess = appliedOk,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .radioConnectionHint(isDeviceConnected),
    ) {
        AdvancedApplyButtonLabel(
            isApplying = isApplying,
            label = stringResource(R.string.settings_advanced_radio_apply),
        )
    }
    PreferenceHubFooter(
        modeDescription,
        enabled = isDeviceConnected && !isApplying,
    )
    if (showHopLimitFooter) {
        PreferenceHubFooter(
            stringResource(R.string.settings_nodes_max_hops_footer_active),
            enabled = isDeviceConnected && !isApplying,
        )
    }

    SettingsWriteFeedback(retryAlert, errorMessage) { errorMessage = null }
}

@Composable
private fun NodesAutoAddTypeToggles(
    snapshot: NodesAutoAddSnapshot,
    draft: NodesAutoAddDraft,
    isApplying: Boolean,
    isDeviceConnected: Boolean,
    onDraftChange: (NodesAutoAddDraft) -> Unit,
) {
    if (snapshot.supportsAutoAddConfig && draft.mode == AutoAddMode.SELECTED_TYPES) {
        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(top = 8.dp),
            title = stringResource(R.string.android_settings_nodes_auto_add_types_header),
            titleEnabled = isDeviceConnected && !isApplying,
        ) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_nodes_auto_add_contacts),
                    checked = draft.autoAddContacts,
                    enabled = isDeviceConnected && !isApplying,
                    isRadioReady = isDeviceConnected,
                    onCheckedChange = { onDraftChange(draft.copy(autoAddContacts = it)) },
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_nodes_auto_add_repeaters),
                    checked = draft.autoAddRepeaters,
                    enabled = isDeviceConnected && !isApplying,
                    isRadioReady = isDeviceConnected,
                    onCheckedChange = { onDraftChange(draft.copy(autoAddRepeaters = it)) },
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_nodes_auto_add_room_servers),
                    checked = draft.autoAddRoomServers,
                    enabled = isDeviceConnected && !isApplying,
                    isRadioReady = isDeviceConnected,
                    onCheckedChange = { onDraftChange(draft.copy(autoAddRoomServers = it)) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NodesAutoAddMaxHops(
    snapshot: NodesAutoAddSnapshot,
    draft: NodesAutoAddDraft,
    isApplying: Boolean,
    isDeviceConnected: Boolean,
    onDraftChange: (NodesAutoAddDraft) -> Unit,
): Boolean {
    val showFooter = snapshot.supportsAutoAddMaxHops &&
        draft.mode != AutoAddMode.MANUAL &&
        draft.autoAddMaxHops > 0
    if (snapshot.supportsAutoAddMaxHops && draft.mode != AutoAddMode.MANUAL) {
        val noLimitLabel = stringResource(R.string.settings_nodes_max_hops_no_limit)
        val directOnlyLabel = stringResource(R.string.settings_nodes_max_hops_direct_only)
        val oneHopLabel = stringResource(R.string.settings_nodes_max_hops_one_hop)
        val options = buildList {
            add(0 to noLimitLabel)
            add(1 to directOnlyLabel)
            add(2 to oneHopLabel)
            for (hops in MAX_HOPS_ADDITIONAL_RANGE) {
                add((hops + 1) to stringResource(R.string.settings_nodes_max_hops_hops, hops))
            }
        }
        PreferenceHubSegmentedSection(
            modifier = Modifier.padding(top = 8.dp),
            contentModifier = Modifier.selectableGroup(),
            title = stringResource(R.string.settings_nodes_max_hops),
            titleEnabled = isDeviceConnected && !isApplying,
        ) {
            options.forEachIndexed { index, (tag, label) ->
                PreferenceHubSegmentedRadioRow(
                    label = label,
                    selected = draft.autoAddMaxHops == tag,
                    shapes = ListItemDefaults.segmentedShapes(index = index, count = options.size),
                    enabled = isDeviceConnected && !isApplying,
                    onSelect = { onDraftChange(draft.copy(autoAddMaxHops = tag)) },
                )
            }
        }
    }
    return showFooter
}

@Composable
private fun autoAddModeLabel(mode: AutoAddMode): String = when (mode) {
    AutoAddMode.MANUAL -> stringResource(R.string.settings_nodes_auto_add_mode_manual)
    AutoAddMode.SELECTED_TYPES -> stringResource(R.string.settings_nodes_auto_add_mode_selected_types)
    AutoAddMode.ALL -> stringResource(R.string.settings_nodes_auto_add_mode_all)
}

val STALE_CLEANUP_DAY_OPTIONS: List<Int> = listOf(7, 14, 30, 90)

private const val STALE_CLEANUP_UNSET = 0

@Composable
fun StaleNodeCleanupSection(
    thresholdDays: Int,
    isDeviceConnected: Boolean,
    onThresholdChange: (Int) -> Unit,
    lastRunSeconds: Long = 0L,
    nowSeconds: () -> Long = { 0L },
    modifier: Modifier = Modifier,
) {
    var enabled by remember(thresholdDays) { mutableStateOf(thresholdDays > 0) }
    Column(modifier.fillMaxWidth()) {
        @OptIn(ExperimentalMaterial3ExpressiveApi::class)
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.settings_nodes_stale_cleanup_header),
            titleEnabled = isDeviceConnected,
            contentModifier = Modifier.selectableGroup(),
        ) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_nodes_stale_cleanup_header),
                    checked = enabled,
                    isRadioReady = isDeviceConnected,
                    onCheckedChange = { on ->
                        enabled = on
                        if (!on) onThresholdChange(STALE_CLEANUP_UNSET)
                    },
                )
            }
            if (enabled) {
                item { shapes ->
                    PreferenceHubSegmentedRadioRow(
                        label = stringResource(R.string.settings_nodes_stale_cleanup_select),
                        selected = thresholdDays == STALE_CLEANUP_UNSET,
                        shapes = shapes,
                        enabled = isDeviceConnected,
                        onSelect = { onThresholdChange(STALE_CLEANUP_UNSET) },
                    )
                }
                STALE_CLEANUP_DAY_OPTIONS.forEach { days ->
                    item(key = days) { shapes ->
                        val label = formatTemplate(
                            stringResource(R.string.settings_nodes_stale_cleanup_days),
                            listOf(days),
                        )
                        PreferenceHubSegmentedRadioRow(
                            label = label,
                            selected = thresholdDays == days,
                            shapes = shapes,
                            enabled = isDeviceConnected,
                            onSelect = { onThresholdChange(days) },
                        )
                    }
                }
                if (shouldShowStaleCleanupLastRun(thresholdDays, lastRunSeconds)) {
                    row {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = formatTemplate(
                                    stringResource(R.string.settings_nodes_stale_cleanup_last_run),
                                    listOf(namedRelativeLabel(lastRunSeconds, nowSeconds())),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = gatedContentColor(
                                    isDeviceConnected,
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                            )
                        }
                    }
                }
            }
        }
        PreferenceHubFooter(
            footerText(enabled = enabled, thresholdDays = thresholdDays, isDeviceConnected = isDeviceConnected),
            enabled = isDeviceConnected,
        )
    }
}

@Composable
private fun footerText(enabled: Boolean, thresholdDays: Int, isDeviceConnected: Boolean): String = when {
    !enabled -> stringResource(R.string.settings_nodes_stale_cleanup_footer_disabled)
    thresholdDays <= 0 -> stringResource(R.string.settings_nodes_stale_cleanup_footer_select)
    isDeviceConnected -> formatTemplate(
        stringResource(R.string.settings_nodes_stale_cleanup_footer_enabled),
        listOf(thresholdDays),
    )
    else -> stringResource(R.string.settings_nodes_stale_cleanup_footer_disconnected)
}

private data class StoredDmAttempts(val direct: Int, val flood: Int)

@Composable
internal fun LocalFloodPreferenceSections(
    preferences: PreferencesStore,
    onPathFallbackChanged: (suspend (Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DirectMessageAttemptSection(preferences)
        PathFallbackSection(preferences, onChanged = onPathFallbackChanged)
    }
}

@Composable
internal fun DirectMessageAttemptSection(preferences: PreferencesStore) {
    var stored by remember(preferences) { mutableStateOf<StoredDmAttempts?>(null) }
    var saving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val failed = stringResource(R.string.contacts_common_error_occurred)
    LaunchedEffect(preferences) {
        runReportingException(onFailure = { errorMessage = failed }) {
            stored = readStoredAttempts(preferences)
        }
    }

    fun save(next: StoredDmAttempts) {
        val current = stored ?: return
        saving = true
        scope.launch {
            try {
                runReportingException(onFailure = { errorMessage = failed }) {
                    if (next.direct != current.direct) {
                        preferences.putInt(PersistenceKeys.DM_DIRECT_ATTEMPTS, next.direct)
                    }
                    if (next.flood != current.flood) {
                        preferences.putInt(PersistenceKeys.DM_FLOOD_ATTEMPTS, next.flood)
                    }
                    stored = next
                }
            } finally {
                saving = false
            }
        }
    }

    val current = stored ?: StoredDmAttempts(
        DMSendBudget.DEFAULT_DIRECT_ATTEMPTS,
        DMSendBudget.DEFAULT_FLOOD_ATTEMPTS,
    )
    val fallsBack = current.flood > 0
    val footer = stringResource(
        if (fallsBack) {
            R.string.settings_direct_messages_attempts_footer_on
        } else {
            R.string.settings_direct_messages_attempts_footer_off
        },
    )
    val ready = stored != null && !saving
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.settings_direct_messages_header),
    ) {
        row {
            SettingsToggleRow(
                label = stringResource(R.string.settings_direct_messages_fallback),
                checked = fallsBack,
                onCheckedChange = { enabled ->
                    save(current.copy(flood = DMSendBudget.floodAttempts(enabled, current.flood)))
                },
                enabled = ready,
                accessibilityHint = footer,
            )
        }
        row {
            RadioOptionPicker(
                label = stringResource(R.string.settings_direct_messages_direct_attempts),
                selected = DMSendBudget.clampedDirectAttempts(current.direct),
                selectedLabel = DMSendBudget.clampedDirectAttempts(current.direct).toString(),
                selectedAccessibilityLabel = DMSendBudget.clampedDirectAttempts(current.direct).toString(),
                accessibilityHint = footer,
                options = DMSendBudget.DIRECT_RANGE.toList(),
                optionLabel = Int::toString,
                optionAccessibilityLabel = Int::toString,
                enabled = ready,
                onSelect = { save(current.copy(direct = DMSendBudget.clampedDirectAttempts(it))) },
            )
        }
        if (fallsBack) {
            row {
                RadioOptionPicker(
                    label = stringResource(R.string.settings_direct_messages_flood_attempts),
                    selected = DMSendBudget.menuFloodAttempts(current.flood),
                    selectedLabel = DMSendBudget.menuFloodAttempts(current.flood).toString(),
                    selectedAccessibilityLabel = DMSendBudget.menuFloodAttempts(current.flood).toString(),
                    accessibilityHint = footer,
                    options = DMSendBudget.ENABLED_FLOOD_RANGE.toList(),
                    optionLabel = Int::toString,
                    optionAccessibilityLabel = Int::toString,
                    enabled = ready,
                    onSelect = { save(current.copy(flood = DMSendBudget.clampedMenuFloodAttempts(it))) },
                )
            }
        }
    }
    PreferenceHubFooter(footer)
    errorMessage?.let { ThreadErrorDialog(message = it, onDismiss = { errorMessage = null }) }
}

@Composable
internal fun PathFallbackSection(preferences: PreferencesStore, onChanged: (suspend (Boolean) -> Unit)? = null) {
    var enabled by remember(preferences) { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val failed = stringResource(R.string.contacts_common_error_occurred)
    LaunchedEffect(preferences) {
        runReportingException(onFailure = { errorMessage = failed }) {
            enabled = RemoteFloodFallback.isEnabled(preferences)
        }
    }
    val shown = enabled ?: PersistenceKeys.DEFAULT_REMOTE_FLOOD_FALLBACK
    val footer = stringResource(
        if (shown) {
            R.string.settings_path_fallback_footer_on
        } else {
            R.string.settings_path_fallback_footer_off
        },
    )
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.settings_path_fallback_header),
    ) {
        row {
            SettingsToggleRow(
                label = stringResource(R.string.settings_path_fallback_fallback),
                checked = shown,
                onCheckedChange = { value ->
                    saving = true
                    scope.launch {
                        try {
                            runReportingException(onFailure = { errorMessage = failed }) {
                                preferences.putBoolean(PersistenceKeys.REMOTE_FLOOD_FALLBACK, value)
                                onChanged?.invoke(value)
                                enabled = value
                            }
                        } finally {
                            saving = false
                        }
                    }
                },
                enabled = enabled != null && !saving,
                accessibilityHint = footer,
            )
        }
    }
    PreferenceHubFooter(footer)
    errorMessage?.let { ThreadErrorDialog(message = it, onDismiss = { errorMessage = null }) }
}

private suspend fun readStoredAttempts(preferences: PreferencesStore): StoredDmAttempts {
    val values = preferences.snapshot()
    return StoredDmAttempts(
        direct = values[PersistenceKeys.DM_DIRECT_ATTEMPTS] as? Int ?: DMSendBudget.DEFAULT_DIRECT_ATTEMPTS,
        flood = values[PersistenceKeys.DM_FLOOD_ATTEMPTS] as? Int ?: DMSendBudget.DEFAULT_FLOOD_ATTEMPTS,
    )
}
