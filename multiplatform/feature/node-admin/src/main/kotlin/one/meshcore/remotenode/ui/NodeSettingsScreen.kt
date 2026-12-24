package one.meshcore.remotenode.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ui.TimestampFormatter
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LocationService
import one.meshcore.remotenode.NodeSettingsValidation
import one.meshcore.remotenode.RegionFloodSpokenLabel
import one.meshcore.remotenode.RegionNameValidator
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RepeaterRegionEntry
import one.meshcore.remotenode.WILDCARD_REGION_NAME
import one.meshcore.remotenode.parentPickerNamedLabel
import one.meshcore.remotenode.regionFloodSpokenLabel
import one.meshcore.remotenode.regionMutationsAllowed
import one.meshcore.settings.ui.RadioOptionPicker
import one.meshcore.settings.ui.SettingsToggleRow
import one.meshcore.settings.ui.enabledContentHeadline
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ButtonIconLabel
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.radioConnectionHint

@Composable
fun NodeSettingsScreen(
    viewModel: NodeSettingsViewModel,
    modifier: Modifier = Modifier,
    routePathContact: ContactDto? = null,
    routePathContacts: List<ContactDto> = emptyList(),
    routePathDiscovered: List<DiscoveredNodeRecord> = emptyList(),
    userLocation: UserLocation? = null,
    locationService: LocationService? = null,
    isRadioReady: Boolean = true,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val controlsReady = isRadioReady && !state.sessionEnded
    val doneActions = nodeSettingsDoneKeyboardActions(LocalFocusManager.current)
    RemoteSettingsLocationHost(
        loadKey = viewModel,
        onLoad = viewModel::loadOpenSections,
        latitudeText = state.identity.latitudeText,
        longitudeText = state.identity.longitudeText,
        locationService = locationService,
        isRadioReady = controlsReady,
        onSave = viewModel::setLocationFromPicker,
        modifier = modifier,
    ) { openLocationPicker ->
        Column(modifier = modifier.preferenceHubScroll()) {
            DismissibleApplyBanner(state.applyBanner, viewModel::clearApplyBanner)
            NodeRadioSection(
                isRadioReady = controlsReady,
                state = state,
                viewModel = viewModel,
                doneActions = doneActions,
            )
            NodeBehaviorSection(
                isRadioReady = controlsReady,
                state = state,
                viewModel = viewModel,
                doneActions = doneActions,
            )
            NodeRegionsSection(isRadioReady = controlsReady, state = state, viewModel = viewModel)
            NodeIdentitySection(
                isRadioReady = controlsReady,
                state = state,
                viewModel = viewModel,
                doneActions = doneActions,
                onPickOnMap = openLocationPicker,
            )
            NodeContactInfoSection(isRadioReady = controlsReady, state = state, viewModel = viewModel)
            NodeSecuritySection(
                isRadioReady = controlsReady,
                state = state,
                viewModel = viewModel,
            )
            NodeDeviceInfoSection(isRadioReady = controlsReady, state = state, viewModel = viewModel)
            NodeDeviceActionsSection(isRadioReady = controlsReady, state = state, viewModel = viewModel)
            routePathContact?.let { routeContact ->
                NodeRoutePathSection(
                    expanded = state.routePathExpanded,
                    onExpandedChange = viewModel::setRoutePathExpanded,
                    contact = routeContact,
                    contacts = routePathContacts,
                    discovered = routePathDiscovered,
                    userLocation = userLocation,
                )
            }
        }

        if (state.showRebootConfirm) {
            RemoteRebootConfirmDialog(
                isRadioReady = controlsReady,
                title = R.string.remotenodes_remote_nodes_settings_reboot_confirm_title,
                message = R.string.remotenodes_remote_nodes_settings_reboot_message,
                onConfirm = viewModel::confirmReboot,
                onDismiss = { viewModel.setShowRebootConfirm(false) },
            )
        }

        state.regions.blockedDeleteRegionName?.let { blockedName ->
            AcknowledgedAlertDialog(
                title = formatTemplate(
                    stringResource(R.string.remotenodes_remote_nodes_settings_regions_cannot_delete),
                    listOf(blockedName),
                ),
                message = stringResource(R.string.remotenodes_remote_nodes_settings_regions_not_empty),
                confirmLabel = stringResource(R.string.remotenodes_remote_nodes_settings_ok),
                onDismiss = viewModel::dismissBlockedDelete,
            )
        }
    }
}

internal val REGION_ADD_CHILD_ICON get() = AppIcons.Add

private const val DEVICE_TIME_SEPARATOR = " - "

fun localDeviceTime(epochSeconds: Long, formatter: TimestampFormatter): String {
    val clock = formatter.clock(epochSeconds) ?: return formatter.unavailable
    val date = formatter.date(epochSeconds) ?: return formatter.unavailable
    return clock + DEVICE_TIME_SEPARATOR + date
}

@Composable
internal fun ContactInfoApplyError(banner: ApplyBanner?) {
    if (banner == null || isSuccessBanner(banner)) return
    ApplyErrorCaption(bannerLabel(banner))
}

@Composable
internal fun ApplyErrorCaption(text: String, modifier: Modifier = Modifier) {
    ApplyOutcomeCaption(text = text, success = false, modifier = modifier)
}

@Composable
fun DismissibleApplyBanner(banner: ApplyBanner?, onClear: () -> Unit) {
    banner?.let { current ->
        ApplyOutcomeCaption(
            text = bannerLabel(current),
            success = isSuccessBanner(current),
            modifier = Modifier
                .padding(horizontal = PreferenceHubHorizontalPadding)
                .clickable(onClick = onClear),
        )
    }
}

@Composable
internal fun ApplyOutcomeCaption(text: String, success: Boolean, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = if (success) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.error
        },
        modifier = modifier.fillMaxWidth(),
    )
}

internal fun isSuccessBanner(banner: ApplyBanner): Boolean = when (banner) {
    ApplyBanner.Success, ApplyBanner.RadioApplied, ApplyBanner.AdvertSent, ApplyBanner.TimeSynced,
    ApplyBanner.RegionsSaved, ApplyBanner.PasswordChanged, ApplyBanner.RebootSent,
    -> true
    else -> false
}

@Composable
internal fun bannerLabel(banner: ApplyBanner): String = when (banner) {
    is ApplyBanner.FirmwareError -> banner.message
    is ApplyBanner.TransportError -> banner.error?.let { localizedRemoteNodeError(it) } ?: banner.message
    is ApplyBanner.UnexpectedResponse -> formatTemplate(
        stringResource(R.string.remotenodes_remote_nodes_settings_unexpected_response),
        listOf(banner.response),
    )
    else -> stringResource(
        regionBannerResource(banner) ?: passwordBannerResource(banner) ?: generalBannerResource(banner),
    )
}

@StringRes private fun regionBannerResource(banner: ApplyBanner): Int? = when (banner) {
    ApplyBanner.RegionsSaved -> R.string.android_remotenodes_remote_nodes_settings_regions_save_success
    ApplyBanner.RegionsSaveFailed -> R.string.remotenodes_remote_nodes_settings_regions_save_failed
    ApplyBanner.RegionUnknown -> R.string.remotenodes_remote_nodes_settings_regions_unknown_region
    ApplyBanner.RegionAddFailed, ApplyBanner.RegionAddValidationFailed ->
        R.string.remotenodes_remote_nodes_settings_regions_add_failed
    ApplyBanner.RegionRemoveFailed -> R.string.remotenodes_remote_nodes_settings_regions_remove_failed
    ApplyBanner.RegionNotEmpty -> R.string.remotenodes_remote_nodes_settings_regions_not_empty
    else -> null
}

@StringRes private fun passwordBannerResource(banner: ApplyBanner): Int? = when (banner) {
    ApplyBanner.PasswordEmpty -> R.string.remotenodes_remote_nodes_settings_password_empty
    ApplyBanner.PasswordMismatch -> R.string.remotenodes_remote_nodes_settings_password_mismatch
    ApplyBanner.PasswordChanged -> R.string.android_remotenodes_remote_nodes_settings_password_changed_success
    ApplyBanner.PasswordFailed -> R.string.remotenodes_remote_nodes_settings_password_change_failed
    else -> null
}

@StringRes private fun generalBannerResource(banner: ApplyBanner): Int = when (banner) {
    ApplyBanner.Success -> R.string.remotenodes_remote_nodes_settings_settings_applied
    ApplyBanner.RadioApplied -> R.string.remotenodes_remote_nodes_settings_radio_applied_success
    ApplyBanner.PartialFailure -> R.string.remotenodes_remote_nodes_settings_some_settings_failed_to_apply
    ApplyBanner.NotLoaded -> R.string.remotenodes_remote_nodes_settings_radio_not_loaded
    ApplyBanner.RebootSent -> R.string.remotenodes_remote_nodes_settings_reboot_sent
    ApplyBanner.AdvertSent -> R.string.remotenodes_remote_nodes_settings_advert_sent
    ApplyBanner.TimeSynced -> R.string.remotenodes_remote_nodes_settings_time_synced
    ApplyBanner.ClockAhead -> R.string.remotenodes_remote_nodes_settings_clock_ahead_error
    ApplyBanner.SyncTimeFailed -> R.string.remotenodes_remote_nodes_settings_sync_time_failed
    ApplyBanner.RadioApplyFailed -> R.string.remotenodes_remote_nodes_settings_radio_apply_failed
    ApplyBanner.NoService -> R.string.remotenodes_remote_nodes_settings_no_service
    else -> R.string.localizable_error_settings_send_failed
}

internal val SETTINGS_FIELD_SPACING = 8.dp
internal val SETTINGS_PROGRESS_SIZE = 20.dp
internal val SETTINGS_DISCLOSURE_BODY_PADDING get() = PreferenceHubCardPadding

internal val SETTINGS_FAILED_TO_LOAD_ICON get() = AppIcons.Warning

internal val PICK_ON_MAP_ICON get() = AppIcons.Map

@Composable
fun SettingsDisclosure(
    isRadioReady: Boolean,
    title: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    isLoading: Boolean,
    onReload: (() -> Unit)? = null,
    footer: String? = null,
    content: @Composable () -> Unit,
) {
    StatusSection(
        title = title,
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        isLoading = isLoading,
        onReload = onReload,
        isRadioReady = isRadioReady,
        footer = footer,
        content = content,
    )
}

@Composable
fun SettingsDisclosureFields(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                top = SETTINGS_DISCLOSURE_BODY_PADDING,
                start = SETTINGS_DISCLOSURE_BODY_PADDING,
                end = SETTINGS_DISCLOSURE_BODY_PADDING,
                bottom = SETTINGS_DISCLOSURE_BODY_PADDING,
            ),
        verticalArrangement = Arrangement.spacedBy(SETTINGS_FIELD_SPACING),
        content = content,
    )
}

@Composable
internal fun ReadOnlyRow(label: String, value: String) {
    ListItem(
        supportingContent = {
            Text(
                value.ifEmpty { stringResource(R.string.android_value_not_set) },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) { Text(label) }
}

@Composable
internal fun LoadingRow() {
    ListItem(
        trailingContent = {
            CircularProgressIndicator(modifier = Modifier.size(SETTINGS_PROGRESS_SIZE), strokeWidth = 2.dp)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) {
        Text(
            text = stringResource(R.string.remotenodes_remote_nodes_settings_loading),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun localizedRemoteNodeError(error: RemoteNodeError): String {
    val args = error.messageFormatArgs()
    return if (args.isEmpty()) {
        stringResource(error.messageResource())
    } else {
        stringResource(error.messageResource(), *args.toTypedArray())
    }
}

@Composable
internal fun FailedToLoadRow(isRadioReady: Boolean, onRetry: () -> Unit, error: RemoteNodeError? = null) {
    val errorText = error?.let { localizedRemoteNodeError(it) }
        ?: stringResource(R.string.remotenodes_remote_nodes_settings_failed_to_load)
    Column(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            leadingContent = {
                Icon(
                    painter = painterResource(SETTINGS_FAILED_TO_LOAD_ICON),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        ) {
            Text(
                text = errorText,
                color = MaterialTheme.colorScheme.error,
            )
        }
        FilledTonalButton(
            onClick = onRetry,
            enabled = isRadioReady,
            modifier = Modifier
                .radioConnectionHint(isRadioReady)
                .fillMaxWidth()
                .padding(
                    start = SETTINGS_DISCLOSURE_BODY_PADDING,
                    end = SETTINGS_DISCLOSURE_BODY_PADDING,
                    bottom = SETTINGS_DISCLOSURE_BODY_PADDING,
                ),
        ) {
            Text(stringResource(R.string.localizable_common_try_again))
        }
    }
}

@Composable
fun SettingsDisclosureBody(
    isRadioReady: Boolean,
    isLoading: Boolean,
    loaded: Boolean,
    sectionError: Boolean,
    onReload: () -> Unit,
    error: RemoteNodeError? = null,
    content: @Composable () -> Unit,
) {
    when {
        isLoading && !loaded -> LoadingRow()
        sectionError && !loaded -> FailedToLoadRow(isRadioReady = isRadioReady, onRetry = onReload, error = error)
        else -> content()
    }
}

@Composable
internal fun OwnerInfoCharCount(length: Int, tooLong: Boolean) {
    Text(
        text = "$length/${NodeSettingsValidation.OWNER_INFO_MAX_LENGTH}",
        style = MaterialTheme.typography.labelSmall,
        color = if (tooLong) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier.fillMaxWidth(),
        textAlign = TextAlign.End,
    )
}

@Composable
internal fun RegionAddButton(
    isRadioReady: Boolean,
    label: String,
    canAdd: Boolean,
    isAddingRegion: Boolean,
    onClick: () -> Unit,
    togglingFlood: Boolean = false,
    settingScope: Boolean = false,
) {
    ApplyButton(
        isRadioReady = isRadioReady,
        label = label,
        enabled = canAdd && !isAddingRegion && !togglingFlood && !settingScope,
        isApplying = isAddingRegion,
        onClick = onClick,
    )
}

@Composable
fun ApplyButton(
    isRadioReady: Boolean,
    label: String,
    enabled: Boolean,
    isApplying: Boolean,
    onClick: () -> Unit,
    showSuccess: Boolean = false,
) {
    val buttonEnabled = isRadioReady && enabled && !showSuccess
    Button(
        onClick = onClick,
        enabled = buttonEnabled,
        modifier = Modifier.fillMaxWidth().radioConnectionHint(isRadioReady),
    ) {
        if (isApplying) {
            FilledButtonProgress()
        }
        Text(label)
    }
}

@Composable
internal fun PickOnMapButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(onClick = onClick, modifier = modifier.fillMaxWidth()) {
        ButtonIconLabel(
            title = stringResource(R.string.remotenodes_remote_nodes_settings_pick_on_map),
            icon = PICK_ON_MAP_ICON,
        )
    }
}

internal sealed interface RegionEditLockState {
    data object Unlocked : RegionEditLockState
    data class Locked(
        val adding: Boolean,
        val removing: Boolean,
        val settingScope: Boolean,
        val togglingFlood: Boolean,
        val saving: Boolean,
        val syncingTime: Boolean,
        val applyingBehavior: Boolean,
    ) : RegionEditLockState

    companion object {
        fun from(state: NodeSettingsState): RegionEditLockState {
            val adding = state.isMutating(RemoteMutation.ADD_REGION)
            val removing = state.isMutating(RemoteMutation.REMOVE_REGION)
            val settingScope = state.isMutating(RemoteMutation.DEFAULT_SCOPE)
            val togglingFlood = state.isMutating(RemoteMutation.REGION_FLOOD)
            val saving = state.isMutating(RemoteMutation.SAVE_REGIONS)
            val syncingTime = state.isMutating(RemoteMutation.TIME_SYNC)
            val applyingBehavior = state.isMutating(RemoteMutation.BEHAVIOR)
            val anyActive = adding ||
                removing ||
                settingScope ||
                togglingFlood ||
                saving ||
                syncingTime ||
                applyingBehavior
            return if (anyActive) {
                Locked(adding, removing, settingScope, togglingFlood, saving, syncingTime, applyingBehavior)
            } else {
                Unlocked
            }
        }
    }
}

private val RegionEditLockState.isAdding: Boolean get() = this is RegionEditLockState.Locked && adding
private val RegionEditLockState.isRemoving: Boolean get() = this is RegionEditLockState.Locked && removing
private val RegionEditLockState.isSettingScope: Boolean get() = this is RegionEditLockState.Locked && settingScope
private val RegionEditLockState.isTogglingFlood: Boolean get() = this is RegionEditLockState.Locked && togglingFlood
private val RegionEditLockState.isSaving: Boolean get() = this is RegionEditLockState.Locked && saving
private val RegionEditLockState.isSyncingTime: Boolean get() = this is RegionEditLockState.Locked && syncingTime
private val RegionEditLockState.isApplyingBehavior: Boolean
    get() = this is RegionEditLockState.Locked && applyingBehavior

private val RegionEditLockState.scopeSyncBlocked: Boolean get() = isSyncingTime || isSettingScope
private val RegionEditLockState.floodOrBehaviorBlocked: Boolean get() = isTogglingFlood || isApplyingBehavior

@Composable
internal fun NodeRegionsSection(isRadioReady: Boolean, state: NodeSettingsState, viewModel: NodeSettingsViewModel) {
    val regions = state.regions
    val locks = RegionEditLockState.from(state)
    SettingsDisclosure(
        expanded = regions.load.expanded,
        onExpandedChange = viewModel::setRegionsExpanded,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_settings_regions),
        isLoading = regions.load.isLoading,
        onReload = viewModel::loadRegions,
        footer = stringResource(R.string.remotenodes_remote_nodes_settings_regions_footer),
    ) {
        SettingsDisclosureBody(
            isRadioReady = isRadioReady,
            isLoading = regions.load.isLoading,
            loaded = regions.load.loaded,
            sectionError = regions.load.hasError,
            onReload = viewModel::loadRegions,
            error = regions.load.error,
        ) {
            val mutationsEnabled = regionMutationsAllowed(
                regionsLoaded = regions.load.loaded,
                isLoadingRegions = regions.load.isLoading,
                isSavingRegions = locks.isSaving,
            )
            val regionActionsEnabled = isRadioReady && mutationsEnabled
            if (regions.entries.isEmpty()) {
                PreferenceHubStatusRow(
                    stringResource(R.string.remotenodes_remote_nodes_settings_regions_empty),
                )
            } else {
                if (regions.supportsRegionDefaultScope) {
                    DefaultScopeRow(
                        isRadioReady = isRadioReady,
                        state = state,
                        viewModel = viewModel,
                        locks = locks,
                    )
                }
                regions.entries.forEach { entry ->
                    RegionRow(
                        isRadioReady = isRadioReady,
                        entry = entry,
                        hasChildren = !entry.isUnscoped &&
                            regions.entries.any { it.parentName == entry.name },
                        mutationsEnabled = mutationsEnabled,
                        regionActionsEnabled = regionActionsEnabled,
                        locks = locks,
                        onToggleFlood = { viewModel.toggleRegionFlood(entry.name) },
                        onAddChild = { viewModel.beginAddChild(entry) },
                        onRemove = { viewModel.removeRegion(entry.name) },
                    )
                }
                PreferenceHubStatusRow(
                    stringResource(R.string.remotenodes_remote_nodes_settings_regions_flood_toggle_caption),
                )
            }
            NodeRegionAddForm(
                isRadioReady = isRadioReady,
                state = state,
                viewModel = viewModel,
                mutationsEnabled = mutationsEnabled,
                locks = locks,
            )
        }
    }
}

@Composable
private fun NodeRegionAddForm(
    isRadioReady: Boolean,
    state: NodeSettingsState,
    viewModel: NodeSettingsViewModel,
    mutationsEnabled: Boolean,
    locks: RegionEditLockState,
) {
    val regions = state.regions
    val parentSyncBlocked = locks.scopeSyncBlocked || locks.isRemoving
    val saveSyncBlocked = locks.scopeSyncBlocked || locks.isApplyingBehavior
    val floodOrBehaviorBlocked = locks.floodOrBehaviorBlocked
    Text(
        text = stringResource(R.string.remotenodes_remote_nodes_settings_regions_add_region_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            start = PreferenceHubCardPadding,
            end = PreferenceHubCardPadding,
            top = SETTINGS_FIELD_SPACING,
        ),
    )
    val unscopedSpoken = stringResource(R.string.remotenodes_remote_nodes_settings_regions_all_traffic)
    val unscopedDisplay = stringResource(R.string.remotenodes_remote_nodes_settings_regions_all_traffic_wildcard)
    val parentOptions = listOf(RepeaterRegionEntry.Parent.Unscoped) +
        regions.entries.filter { !it.isUnscoped }.map { RepeaterRegionEntry.Parent.Named(it.name) }
    val parentOptionEnabled = regionDefaultScopeEnabled(
        isRadioReady = isRadioReady,
        mutationsEnabled = mutationsEnabled,
        syncBlocked = parentSyncBlocked,
        adding = locks.isAdding,
        togglingFlood = locks.isTogglingFlood,
    )
    RadioOptionPicker(
        label = stringResource(R.string.remotenodes_remote_nodes_settings_regions_parent),
        selected = regions.newRegionParent,
        selectedLabel = parentPickerNamedLabel(regions.newRegionParent) ?: unscopedDisplay,
        selectedAccessibilityLabel = parentPickerNamedLabel(regions.newRegionParent) ?: unscopedSpoken,
        accessibilityHint = if (isRadioReady) {
            stringResource(R.string.remotenodes_remote_nodes_settings_regions_parent)
        } else {
            stringResource(R.string.localizable_accessibility_requires_radio_connection)
        },
        options = parentOptions,
        optionLabel = { parent -> parentPickerNamedLabel(parent) ?: unscopedDisplay },
        optionAccessibilityLabel = { parent -> parentPickerNamedLabel(parent) ?: unscopedSpoken },
        enabled = regionDefaultScopeEnabled(
            isRadioReady = isRadioReady,
            mutationsEnabled = mutationsEnabled,
            syncBlocked = locks.isSyncingTime,
        ),
        onSelect = viewModel::setNewRegionParent,
        valueEnabled = parentOptionEnabled,
        iconEnabled = parentOptionEnabled,
        labelEnabled = parentOptionEnabled,
    )
    val existingRegionNames = regions.entries.map { it.name }
    val regionNameError = RegionNameValidator.inlineError(regions.newRegionName, existingRegionNames)
    SettingsDisclosureFields {
        AppOutlinedTextField(
            value = regions.newRegionName,
            onValueChange = viewModel::setNewRegionName,
            enabled = !locks.isAdding,
            label = { Text(stringResource(R.string.remotenodes_remote_nodes_settings_regions_region_name)) },
            singleLine = true,
            isError = regionNameError != null,
            supportingText = regionNameValidationText(regionNameError),
            modifier = Modifier.fillMaxWidth(),
        )
        RegionAddButton(
            isRadioReady = isRadioReady,
            label = stringResource(R.string.remotenodes_remote_nodes_settings_regions_add_region),
            canAdd = RegionNameValidator.isValid(regions.newRegionName, existingRegionNames) &&
                mutationsEnabled &&
                !locks.isSyncingTime &&
                !locks.isRemoving,
            togglingFlood = floodOrBehaviorBlocked,
            settingScope = locks.isSettingScope,
            isAddingRegion = locks.isAdding,
            onClick = viewModel::addRegion,
        )
        ApplyButton(
            isRadioReady = isRadioReady,
            label = stringResource(R.string.remotenodes_remote_nodes_settings_regions_save_to_device),
            enabled = regions.hasUnsavedChanges &&
                !locks.isSaving &&
                !saveSyncBlocked &&
                !locks.isRemoving &&
                !locks.isAdding &&
                !locks.isTogglingFlood,
            isApplying = locks.isSaving,
            showSuccess = state.isFlashing(RemoteMutation.SAVE_REGIONS),
            onClick = viewModel::saveRegions,
        )
    }
}

@Composable
private fun DefaultScopeRow(
    isRadioReady: Boolean,
    state: NodeSettingsState,
    viewModel: NodeSettingsViewModel,
    locks: RegionEditLockState,
) {
    val regions = state.regions
    val syncBlocked = locks.scopeSyncBlocked
    val floodBlocked = locks.floodOrBehaviorBlocked
    val noneLabel = stringResource(R.string.remotenodes_remote_nodes_settings_regions_no_default)
    if (regions.defaultScopeLoaded) {
        val names = regions.entries.filter { !it.isUnscoped }.map { it.name }.toMutableList()
        val current = regions.defaultScopeName
        if (current != null && current != WILDCARD_REGION_NAME && current !in names) {
            names.add(current)
        }
        val options: List<String?> = listOf(null) + names
        val scopeMutationsEnabled = regionMutationsAllowed(
            regionsLoaded = regions.load.loaded,
            isLoadingRegions = regions.load.isLoading,
            isSavingRegions = locks.isSaving,
        )
        val scopeEnabled = regionDefaultScopeEnabled(
            isRadioReady = isRadioReady,
            mutationsEnabled = scopeMutationsEnabled,
            syncBlocked = locks.isSyncingTime,
        )
        val scopeOptionEnabled = regionDefaultScopeEnabled(
            isRadioReady = isRadioReady,
            mutationsEnabled = scopeMutationsEnabled,
            syncBlocked = syncBlocked,
            adding = locks.isAdding,
            togglingFlood = floodBlocked,
        ) &&
            !locks.isRemoving
        RadioOptionPicker(
            label = stringResource(R.string.remotenodes_remote_nodes_settings_regions_default_scope),
            selected = current,
            selectedLabel = current ?: noneLabel,
            selectedAccessibilityLabel = current ?: noneLabel,
            accessibilityHint = if (isRadioReady) {
                stringResource(R.string.remotenodes_remote_nodes_settings_regions_default_scope_caption)
            } else {
                stringResource(R.string.localizable_accessibility_requires_radio_connection)
            },
            options = options,
            optionLabel = { it ?: noneLabel },
            optionAccessibilityLabel = { it ?: noneLabel },
            enabled = scopeEnabled,
            onSelect = viewModel::setDefaultScope,
            valueEnabled = scopeOptionEnabled,
            iconEnabled = scopeOptionEnabled,
            labelEnabled = scopeOptionEnabled,
        )
    } else if (regions.isLoadingDefaultScope) {
        LoadingRow()
    } else {
        ApplyButton(
            isRadioReady = isRadioReady,
            label = stringResource(R.string.remotenodes_remote_nodes_settings_regions_load_default_scope),
            enabled = regionLoadDefaultEnabled(
                mutationsEnabled = regionMutationsAllowed(
                    regionsLoaded = regions.load.loaded,
                    isLoadingRegions = regions.load.isLoading,
                    isSavingRegions = locks.isSaving,
                ),
                syncBlocked = syncBlocked,
                removing = locks.isRemoving,
                adding = locks.isAdding,
                togglingFlood = floodBlocked,
            ),
            isApplying = false,
            onClick = viewModel::loadDefaultScope,
        )
    }
    PreferenceHubStatusRow(
        stringResource(R.string.remotenodes_remote_nodes_settings_regions_default_scope_caption),
    )
}

@Composable
private fun RegionRow(
    isRadioReady: Boolean,
    entry: RepeaterRegionEntry,
    hasChildren: Boolean,
    mutationsEnabled: Boolean,
    regionActionsEnabled: Boolean,
    locks: RegionEditLockState,
    onToggleFlood: () -> Unit,
    onAddChild: () -> Unit,
    onRemove: () -> Unit,
) {
    val syncBlocked = locks.isSyncingTime
    val floodBlocked = locks.floodOrBehaviorBlocked
    val indentPerLevelDp = maxOf(1, (REGION_INDENT_PER_LEVEL_DP * LocalDensity.current.fontScale).toInt())
    val visibleDepth = visibleRegionDepth(entry.depth, indentPerLevelDp)
    val regionName = if (entry.isUnscoped) {
        stringResource(R.string.remotenodes_remote_nodes_settings_regions_all_traffic_wildcard)
    } else {
        entry.name
    }
    val unscopedSpoken = stringResource(R.string.remotenodes_remote_nodes_settings_regions_all_traffic)
    val spoken = when (val label = regionFloodSpokenLabel(entry)) {
        RegionFloodSpokenLabel.Unscoped -> unscopedSpoken
        is RegionFloodSpokenLabel.NameOnly -> label.name
        is RegionFloodSpokenLabel.ChildOfNamed ->
            formatTemplate(
                stringResource(R.string.remotenodes_remote_nodes_settings_regions_child_of),
                listOf(label.name, label.parent),
            )
        is RegionFloodSpokenLabel.ChildOfUnscoped ->
            formatTemplate(
                stringResource(R.string.remotenodes_remote_nodes_settings_regions_child_of),
                listOf(label.name, unscopedSpoken),
            )
    }
    val scopeWriteBlocked = syncBlocked || locks.isSettingScope
    val nameEnabled = regionRowActionEnabled(
        regionActionsEnabled,
        syncBlocked,
        removing = locks.isRemoving,
    )
    val addChildHeadlineEnabled = regionRowActionEnabled(
        mutationsEnabled,
        scopeWriteBlocked,
        removing = locks.isRemoving,
        adding = locks.isAdding,
        togglingFlood = floodBlocked,
    )
    val deleteEnabled = regionRowActionEnabled(
        regionActionsEnabled,
        scopeWriteBlocked,
        adding = locks.isAdding,
        togglingFlood = floodBlocked,
    )
    val addChildEnabled = regionRowActionEnabled(mutationsEnabled, syncBlocked)
    val addChildLabel = stringResource(R.string.remotenodes_remote_nodes_settings_regions_add_child)
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ListItem(
            trailingContent = if (!entry.isUnscoped) {
                {
                    RegionDeleteButton(
                        isRadioReady = isRadioReady,
                        deleteEnabled = deleteEnabled,
                        isRemovingRegion = locks.isRemoving,
                        onRemove = onRemove,
                    )
                }
            } else {
                null
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (visibleDepth > 0) {
                    RegionGutter(
                        depth = visibleDepth,
                        indentPerLevelDp = indentPerLevelDp,
                        enabled = regionRowActionEnabled(
                            mutationsEnabled,
                            syncBlocked = locks.isSettingScope,
                            removing = locks.isRemoving,
                            adding = locks.isAdding,
                            togglingFlood = floodBlocked,
                        ),
                    )
                }
                Text(
                    text = regionName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (!entry.isUnscoped && hasChildren) FontWeight.Medium else FontWeight.Normal,
                    color = gatedContentColor(
                        enabled = regionRowActionEnabled(
                            regionActionsEnabled,
                            scopeWriteBlocked,
                            removing = locks.isRemoving,
                            adding = locks.isAdding,
                            togglingFlood = floodBlocked,
                        ),
                        color = if (entry.isUnscoped) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    ),
                    modifier = Modifier.semantics { contentDescription = spoken },
                )
            }
        }
        SettingsToggleRow(
            label = stringResource(R.string.android_remotenodes_remote_nodes_settings_regions_allow_flood),
            checked = entry.floodAllowed,
            onCheckedChange = { onToggleFlood() },
            enabled = nameEnabled,
            labelEnabled = regionRowActionEnabled(
                regionActionsEnabled,
                scopeWriteBlocked,
                removing = locks.isRemoving,
                adding = locks.isAdding,
                togglingFlood = floodBlocked,
            ),
            switchEnabled = regionRowActionEnabled(
                regionActionsEnabled,
                scopeWriteBlocked,
                removing = locks.isRemoving,
                adding = locks.isAdding,
                togglingFlood = floodBlocked,
            ),
            isRadioReady = isRadioReady,
            accessibilityHint = stringResource(
                R.string.remotenodes_remote_nodes_settings_regions_flood_toggle_hint,
            ),
        )
        ListItem(
            leadingContent = {
                Icon(
                    painter = painterResource(REGION_ADD_CHILD_ICON),
                    contentDescription = null,
                    tint = gatedContentColor(addChildHeadlineEnabled, LocalContentColor.current),
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth().clickable(
                enabled = addChildEnabled,
                onClick = onAddChild,
            ),
        ) { enabledContentHeadline(addChildLabel, addChildHeadlineEnabled) }
    }
}

@Composable
private fun regionNameValidationText(error: RegionNameValidator.ValidationError?): (@Composable () -> Unit)? {
    val message = when (error) {
        RegionNameValidator.ValidationError.InvalidCharacters ->
            stringResource(R.string.remotenodes_remote_nodes_settings_regions_invalid_name)
        is RegionNameValidator.ValidationError.TooLong ->
            stringResource(
                R.string.remotenodes_remote_nodes_settings_regions_name_too_long,
                error.maxBytes,
            )
        RegionNameValidator.ValidationError.Duplicate ->
            stringResource(R.string.remotenodes_remote_nodes_settings_regions_duplicate)
        RegionNameValidator.ValidationError.Empty, null -> return null
    }
    return { Text(message, color = MaterialTheme.colorScheme.error) }
}

private const val REGION_INDENT_PER_LEVEL_DP = 12
private const val REGION_INDENT_MAX_GUTTER_DP = 48
private const val REGION_MAX_VISUAL_INDENT_DEPTH = 4
private const val REGION_SPINE_WIDTH_DP = 2
private fun regionRowActionEnabled(
    regionActionsEnabled: Boolean,
    syncBlocked: Boolean,
    removing: Boolean = false,
    adding: Boolean = false,
    togglingFlood: Boolean = false,
): Boolean = regionActionsEnabled && !syncBlocked && !removing && !adding && !togglingFlood

private fun regionLoadDefaultEnabled(
    mutationsEnabled: Boolean,
    syncBlocked: Boolean,
    removing: Boolean,
    adding: Boolean = false,
    togglingFlood: Boolean = false,
): Boolean = mutationsEnabled && !syncBlocked && !removing && !adding && !togglingFlood

private fun regionDefaultScopeEnabled(
    isRadioReady: Boolean,
    mutationsEnabled: Boolean,
    syncBlocked: Boolean,
    adding: Boolean = false,
    togglingFlood: Boolean = false,
): Boolean = isRadioReady && mutationsEnabled && !syncBlocked && !adding && !togglingFlood

internal fun visibleRegionDepth(regionDepth: Int, indentPerLevelDp: Int = REGION_INDENT_PER_LEVEL_DP): Int {
    if (regionDepth <= 0) return 0
    val depthCap = minOf(regionDepth, REGION_MAX_VISUAL_INDENT_DEPTH)
    val widthCap = maxOf(1, REGION_INDENT_MAX_GUTTER_DP / indentPerLevelDp)
    return minOf(depthCap, widthCap)
}

@Composable
private fun RegionGutter(depth: Int, indentPerLevelDp: Int, enabled: Boolean) {
    val spine = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant)
    Row(modifier = Modifier.fillMaxHeight()) {
        repeat(depth) {
            Box(
                modifier = Modifier
                    .width(indentPerLevelDp.dp)
                    .fillMaxHeight(),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    Modifier
                        .width(REGION_SPINE_WIDTH_DP.dp)
                        .fillMaxHeight()
                        .background(spine),
                )
            }
        }
    }
}

@Composable
internal fun NodeDeviceInfoSection(isRadioReady: Boolean, state: NodeSettingsState, viewModel: NodeSettingsViewModel) {
    RemoteDeviceInfoSection(
        onExpandedChange = viewModel::setDeviceInfoExpanded,
        isRadioReady = isRadioReady,
        fields = state.deviceInfo,
        footer = R.string.remotenodes_remote_nodes_settings_device_info_footer,
        onReload = viewModel::loadDeviceInfo,
    )
}

@Composable
internal fun NodeIdentitySection(
    isRadioReady: Boolean,
    state: NodeSettingsState,
    viewModel: NodeSettingsViewModel,
    doneActions: KeyboardActions,
    onPickOnMap: () -> Unit,
) {
    RemoteIdentitySection(
        onExpandedChange = viewModel::setIdentityExpanded,
        isRadioReady = isRadioReady,
        fields = state.identity,
        isApplying = state.isMutating(RemoteMutation.IDENTITY),
        applySuccess = state.isFlashing(RemoteMutation.IDENTITY),
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.IDENTITY),
        doneActions = doneActions,
        nameLabel = R.string.remotenodes_remote_nodes_name,
        onReload = viewModel::loadIdentity,
        onNameChange = viewModel::setName,
        onLatitudeChange = viewModel::setLatitudeText,
        onLongitudeChange = viewModel::setLongitudeText,
        onPickOnMap = onPickOnMap,
        onApply = viewModel::applyIdentity,
    )
}

@Composable
internal fun NodeRadioSection(
    isRadioReady: Boolean,
    state: NodeSettingsState,
    viewModel: NodeSettingsViewModel,
    doneActions: KeyboardActions,
) {
    RemoteRadioSection(
        onExpandedChange = viewModel::setRadioExpanded,
        isRadioReady = isRadioReady,
        fields = state.radio,
        isApplying = state.isMutating(RemoteMutation.RADIO),
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.RADIO),
        footer = R.string.remotenodes_remote_nodes_settings_radio_footer,
        restartWarning = R.string.remotenodes_remote_nodes_settings_radio_restart_warning,
        doneActions = doneActions,
        onReload = viewModel::loadRadio,
        onFrequencyChange = viewModel::setFrequencyText,
        onBandwidth = viewModel::setBandwidth,
        onSpreadingFactor = viewModel::setSpreadingFactor,
        onCodingRate = viewModel::setCodingRate,
        onApply = viewModel::applyRadio,
    )
}

@Composable
internal fun NodeContactInfoSection(isRadioReady: Boolean, state: NodeSettingsState, viewModel: NodeSettingsViewModel) {
    RemoteContactInfoSection(
        onExpandedChange = viewModel::setContactInfoExpanded,
        isRadioReady = isRadioReady,
        fields = state.contactInfo,
        applyBanner = state.applyBanner,
        isApplying = state.isMutating(RemoteMutation.CONTACT_INFO),
        applySuccess = state.isFlashing(RemoteMutation.CONTACT_INFO),
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.CONTACT_INFO),
        onReload = viewModel::loadContactInfo,
        onOwnerInfoChange = viewModel::setOwnerInfo,
        onApply = viewModel::applyContactInfo,
    )
}

fun repeaterBehaviorFooter(base: String, hiddenSentence: String, hiddenFromDiscover: Boolean): String =
    if (hiddenFromDiscover) "$base\n\n$hiddenSentence" else base

@Composable
internal fun NodeBehaviorSection(
    isRadioReady: Boolean,
    state: NodeSettingsState,
    viewModel: NodeSettingsViewModel,
    doneActions: KeyboardActions,
) {
    RemoteBehaviorSection(
        onExpandedChange = viewModel::setBehaviorExpanded,
        isRadioReady = isRadioReady,
        fields = state.behavior,
        isApplying = state.isMutating(RemoteMutation.BEHAVIOR),
        applySuccess = state.isFlashing(RemoteMutation.BEHAVIOR),
        syncBlocked = state.isBehaviorBlocked(),
        footer = repeaterBehaviorFooter(
            base = stringResource(R.string.remotenodes_remote_nodes_settings_behavior_footer),
            hiddenSentence = stringResource(R.string.remotenodes_remote_nodes_settings_hidden_from_discover_footer),
            hiddenFromDiscover = state.isHiddenFromDiscover,
        ),
        doneActions = doneActions,
        onReload = viewModel::loadBehavior,
        onAdvertIntervalChange = viewModel::setAdvertIntervalText,
        onFloodAdvertIntervalChange = viewModel::setFloodAdvertIntervalText,
        onFloodMaxHopsChange = viewModel::setFloodMaxHopsText,
        onApply = viewModel::applyBehavior,
        beforeFields = {
            SettingsToggleRow(
                label = stringResource(R.string.remotenodes_remote_nodes_settings_repeater_mode),
                checked = state.repeaterEnabled,
                onCheckedChange = viewModel::setRepeaterEnabled,
            )
        },
    )
}

@Composable
internal fun NodeSecuritySection(isRadioReady: Boolean, state: NodeSettingsState, viewModel: NodeSettingsViewModel) {
    RemoteSecuritySection(
        onExpandedChange = viewModel::setSecurityExpanded,
        isRadioReady = isRadioReady,
        fields = state.security,
        isChangingPassword = state.isMutating(RemoteMutation.PASSWORD),
        changePasswordSuccess = state.isFlashing(RemoteMutation.PASSWORD),
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.PASSWORD),
        onNewPassword = viewModel::setNewPassword,
        onConfirmPassword = viewModel::setConfirmPassword,
        onChangePassword = viewModel::changePassword,
    )
}

@Composable
internal fun NodeDeviceActionsSection(
    isRadioReady: Boolean,
    state: NodeSettingsState,
    viewModel: NodeSettingsViewModel,
) {
    RemoteDeviceActionsSection(
        onExpandedChange = viewModel::setDeviceActionsExpanded,
        isRadioReady = isRadioReady,
        expanded = state.deviceActionsExpanded,
        activeMutations = state.activeMutations,
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.TIME_SYNC),
        onSendAdvert = viewModel::sendAdvert,
        onSyncTime = viewModel::syncTime,
        onReboot = { viewModel.setShowRebootConfirm(true) },
    )
}

@Composable
fun RemoteDeviceActionsSection(
    isRadioReady: Boolean,
    expanded: Boolean,
    activeMutations: Set<RemoteMutation>,
    syncBlocked: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSendAdvert: () -> Unit,
    onSyncTime: () -> Unit,
    onReboot: () -> Unit,
) {
    val isSendingAdvert = RemoteMutation.ADVERT in activeMutations
    val isSyncingTime = RemoteMutation.TIME_SYNC in activeMutations
    val isRebooting = RemoteMutation.REBOOT in activeMutations
    SettingsDisclosure(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_settings_device_actions),
        isLoading = false,
    ) {
        SettingsDisclosureFields {
            ApplyButton(
                isRadioReady = isRadioReady,
                label = stringResource(R.string.remotenodes_remote_nodes_settings_send_advert),
                enabled = !isSendingAdvert,
                isApplying = isSendingAdvert,
                onClick = onSendAdvert,
            )
            ApplyButton(
                isRadioReady = isRadioReady,
                label = stringResource(R.string.remotenodes_remote_nodes_settings_sync_time),
                enabled = !isSyncingTime && !syncBlocked,
                isApplying = isSyncingTime,
                onClick = onSyncTime,
            )
            ApplyButton(
                isRadioReady = isRadioReady,
                label = stringResource(R.string.remotenodes_remote_nodes_settings_reboot_device),
                enabled = !isRebooting,
                isApplying = isRebooting,
                onClick = onReboot,
            )
        }
    }
}
