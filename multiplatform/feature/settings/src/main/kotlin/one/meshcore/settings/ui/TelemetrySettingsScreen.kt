package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.backup.ContactDto
import one.meshcore.contact.collectContactUiReloads
import one.meshcore.contact.displayName
import one.meshcore.contact.getContacts
import one.meshcore.contact.setTelemetryPermissions
import one.meshcore.contact.ui.ContactAvatar
import one.meshcore.contact.ui.rememberContactServiceErrorText
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.settings.TelemetryAudience
import one.meshcore.settings.TelemetryCategory
import one.meshcore.settings.TelemetryModes
import one.meshcore.settings.TelemetrySharingSummary
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.radioConnectionHint

private val CONTACT_AVATAR_DP = 30.dp
private val FAVORITE_STAR_SIZE = 16.dp
private val PICKER_TRAILING_GAP = 4.dp
private val CONTACTS_EMPTY_PADDING = 24.dp
private val CONTACTS_EMPTY_GAP = 8.dp
private val CONTACTS_ROW_GAP = 12.dp
private val FOOTER_LINE_GAP = 6.dp

@Composable
internal fun TelemetrySettingsScreen(
    viewModel: AdvancedSettingsViewModel,
    onOpenContactSharing: (Uuid) -> Unit,
    onMaxRetriesExceeded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val settingsSnapshot by viewModel.settingsState.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isReady = connectionState.isReady
    val settingsErrorText = rememberSettingsErrorText()
    val contactErrorText = rememberContactServiceErrorText()
    val scope = rememberCoroutineScope()

    val state = remember(viewModel) { TelemetrySettingsState(scope) }
    val host = TelemetrySettingsHost(
        writeMode = viewModel.setNamedTelemetryMode,
        fetchContacts = { radioId ->
            viewModel.contactStore()?.fetchContacts(radioId)
                ?: viewModel.contactService()?.getContacts(radioId)
                ?: emptyList()
        },
        setPermissions = { contactId, shareBase, shareLocation, shareEnvironment ->
            val service = viewModel.contactService() ?: error("No radio connected")
            service.setTelemetryPermissions(contactId, shareBase, shareLocation, shareEnvironment)
        },
        connectedModes = { settingsSnapshot.device.otherParams?.telemetryModes },
        currentRadioId = viewModel.currentRadioId,
        isRadioReady = { isReady },
        errorText = { error ->
            if (error is one.meshcore.settings.SettingsServiceError) {
                settingsErrorText(error)
            } else {
                contactErrorText(error)
            }
        },
    )
    state.updateHost(host)

    DisposableEffect(state) {
        state.activate()
        onDispose { state.deactivate() }
    }

    val radioId = viewModel.currentRadioId()
    val contactService = viewModel.contactService()
    LaunchedEffect(state, radioId, contactService) {
        state.reloadContacts()
    }
    LaunchedEffect(state, contactService, viewModel.contactInvalidations) {
        collectContactUiReloads(
            service = contactService,
            invalidations = viewModel.contactInvalidations,
        ) {
            state.reloadContacts()
        }
    }

    TelemetrySettingsContent(
        state = state,
        isReady = isReady,
        onOpenContactSharing = onOpenContactSharing,
        onMaxRetriesExceeded = onMaxRetriesExceeded,
        modifier = modifier,
    )
}

@Composable
internal fun TelemetrySettingsContent(
    state: TelemetrySettingsState,
    isReady: Boolean,
    onOpenContactSharing: (Uuid) -> Unit,
    onMaxRetriesExceeded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val modes = state.displayedModes
    val baseAudience = state.audience(TelemetryCategory.BASE)

    Column(
        modifier.preferenceHubScroll(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TelemetryAudienceSection(
            modes = modes,
            baseAudience = baseAudience,
            isReady = isReady,
            isSaving = state.isSaving,
            onSelectAudience = { category, audience ->
                state.selectAudience(audience, category, onMaxRetriesExceeded)
            },
            footerLines = telemetrySettingsFooterLines(modes, context),
        )

        if (state.showsContactsSection) {
            TelemetryContactsSection(
                state = state,
                modes = modes,
                onOpenContactSharing = onOpenContactSharing,
                modifier = Modifier.padding(top = PreferenceHubSectionGap),
            )
        }
    }

    state.pendingLocationEveryoneConfirmation?.let { confirmation ->
        LocationEveryoneConfirmationDialog(
            confirmation = confirmation,
            isShareDisabled = state.isSaving || !isReady,
            onShare = { state.confirmLocationEveryone(confirmation, onMaxRetriesExceeded) },
            onCancel = { state.cancelLocationEveryone(confirmation) },
        )
    }

    SettingsWriteFeedback(
        retryAlert = state.retryAlert,
        errorMessage = state.errorMessage,
        onDismissError = { state.errorMessage = null },
    )
}

@Composable
private fun TelemetryAudienceSection(
    modes: TelemetryModes,
    baseAudience: TelemetryAudience,
    isReady: Boolean,
    isSaving: Boolean,
    onSelectAudience: (TelemetryCategory, TelemetryAudience) -> Unit,
    footerLines: List<String>,
) {
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.settings_telemetry_who_can_request),
    ) {
        TelemetryCategory.entries.forEach { category ->
            val categoryAllowed = category == TelemetryCategory.BASE || baseAudience != TelemetryAudience.OFF
            val enabled = isReady && !isSaving && categoryAllowed
            row {
                TelemetryAudiencePickerRow(
                    label = category.localizedHeader(),
                    selected = modes.audience(category),
                    enabled = enabled,
                    isRadioReady = isReady,
                    onSelect = { audience -> onSelectAudience(category, audience) },
                )
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(FOOTER_LINE_GAP)) {
        footerLines.forEach { line ->
            PreferenceHubFooter(line)
        }
    }
}

@Composable
private fun TelemetryAudiencePickerRow(
    label: String,
    selected: TelemetryAudience,
    enabled: Boolean,
    isRadioReady: Boolean,
    onSelect: (TelemetryAudience) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ListItem(
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PICKER_TRAILING_GAP),
                ) {
                    Text(
                        text = selected.localizedTitle(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant),
                    )
                    Icon(
                        painter = painterResource(AppIcons.ExpandMore),
                        contentDescription = null,
                        tint = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant),
                    )
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .fillMaxWidth()
                .radioConnectionHint(isRadioReady)
                .clickable(enabled = enabled) { expanded = true },
        ) {
            enabledContentHeadline(text = label, enabled = enabled)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            TelemetryAudience.entries.forEach { audience ->
                McMenuItem(
                    text = audience.localizedTitle(),
                    selected = audience == selected,
                    onClick = {
                        expanded = false
                        onSelect(audience)
                    },
                )
            }
        }
    }
}

@Composable
private fun TelemetryContactsSection(
    state: TelemetrySettingsState,
    modes: TelemetryModes,
    onOpenContactSharing: (Uuid) -> Unit,
    modifier: Modifier = Modifier,
) {
    val filtered = state.filteredContacts
    Column(modifier) {
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.settings_telemetry_contacts_header),
        ) {
            row {
                AppSearchField(
                    value = state.searchText,
                    onValueChange = { state.searchText = it },
                    placeholder = stringResource(R.string.settings_telemetry_contacts_search_prompt),
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_telemetry_contacts_favorites_only),
                    checked = state.showFavoritesOnly,
                    onCheckedChange = { state.showFavoritesOnly = it },
                )
            }
            if (filtered.isEmpty()) {
                row {
                    TelemetryContactsEmpty(
                        searchText = state.searchText,
                        showFavoritesOnly = state.showFavoritesOnly,
                    )
                }
            } else {
                filtered.forEach { contact ->
                    row {
                        TelemetryContactRow(
                            contact = contact,
                            modes = modes,
                            onClick = { onOpenContactSharing(contact.id) },
                        )
                    }
                }
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_telemetry_contacts_footer))
    }
}

@Composable
private fun TelemetryContactRow(contact: ContactDto, modes: TelemetryModes, onClick: () -> Unit) {
    val summary = TelemetrySharingSummary.summarize(contact.flags, modes)
    ListItem(
        leadingContent = {
            ContactAvatar(contact = contact, size = CONTACT_AVATAR_DP)
        },
        supportingContent = {
            Text(
                text = summary.localizedText(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CONTACTS_ROW_GAP),
            ) {
                if (contact.isFavorite) {
                    Icon(
                        painter = painterResource(AppIcons.Star),
                        contentDescription = stringResource(R.string.contacts_row_favorite),
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(FAVORITE_STAR_SIZE),
                    )
                }
                Icon(
                    painter = painterResource(AppIcons.ChevronRight),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Text(text = contact.displayName)
    }
}

@Composable
private fun TelemetryContactsEmpty(searchText: String, showFavoritesOnly: Boolean) {
    val icon: Int
    val title: String
    val description: String
    when {
        searchText.isNotEmpty() -> {
            icon = AppIcons.Search
            title = stringResource(R.string.settings_telemetry_contacts_no_results)
            description = stringResource(R.string.settings_telemetry_contacts_no_results_description, searchText)
        }
        showFavoritesOnly -> {
            icon = AppIcons.StarSlash
            title = stringResource(R.string.settings_telemetry_contacts_no_favorites)
            description = stringResource(R.string.settings_telemetry_contacts_no_favorites_description)
        }
        else -> {
            icon = AppIcons.GroupOff
            title = stringResource(R.string.settings_telemetry_contacts_no_contacts)
            description = stringResource(R.string.settings_telemetry_contacts_no_contacts_description)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(CONTACTS_EMPTY_PADDING),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(CONTACTS_EMPTY_GAP, Alignment.CenterVertically),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier)
    }
}

@Composable
private fun LocationEveryoneConfirmationDialog(
    confirmation: LocationEveryoneConfirmation,
    isShareDisabled: Boolean,
    onShare: () -> Unit,
    onCancel: () -> Unit,
) {
    val message = if (confirmation.baseAudience == TelemetryAudience.CONTACTS) {
        stringResource(R.string.settings_telemetry_location_confirm_message_contacts)
    } else {
        stringResource(R.string.settings_telemetry_location_confirm_message)
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.settings_telemetry_location_confirm_title)) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onShare, enabled = !isShareDisabled) {
                Text(stringResource(R.string.settings_telemetry_location_confirm_share))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}
