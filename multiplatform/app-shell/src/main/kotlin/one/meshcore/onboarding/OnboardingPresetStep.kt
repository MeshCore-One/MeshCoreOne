package one.meshcore.onboarding

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import one.meshcore.backup.RegionSelection
import one.meshcore.core.resources.R
import one.meshcore.map.regionDisplayName
import one.meshcore.settings.RadioPreset
import one.meshcore.settings.RadioRegion
import one.meshcore.settings.ui.RadioPresetListItem
import one.meshcore.settings.ui.RetryAlert
import one.meshcore.settings.ui.rememberRetryAlertState
import one.meshcore.settings.ui.rememberSettingsErrorText
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.rememberAppHaptics

@Composable
internal fun PresetStep(viewModel: OnboardingViewModel) {
    val region = viewModel.regionSelection()
    PresetPickerState(viewModel = viewModel, region = region)
}

@Composable
private fun PresetPickerState(viewModel: OnboardingViewModel, region: RegionSelection?) {
    val commitScope = viewModel.viewModelScope
    val haptics = rememberAppHaptics()
    var isApplying by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val retryAlert = rememberRetryAlertState()
    val presets = remember(region) { onboardingSelectablePresets(region) }
    val byRegion = remember(presets) { presets.groupBy { it.region } }
    val selectedId by viewModel.selectedPresetId.collectAsStateWithLifecycle()
    val selectedPreset = presets.firstOrNull { it.id == selectedId }
    val notConnectedMessage = stringResource(R.string.onboarding_preset_error_not_connected)
    val rowHint = stringResource(R.string.onboarding_preset_row_accessibility_hint)
    val settingsErrorText = rememberSettingsErrorText()
    val retryFallbackMessage = stringResource(R.string.settings_alert_retry_fallback_message)
    val currentViewModel by rememberUpdatedState(viewModel)
    val currentNotConnectedMessage by rememberUpdatedState(notConnectedMessage)
    val currentSettingsErrorText by rememberUpdatedState(settingsErrorText)
    val currentRetryFallbackMessage by rememberUpdatedState(retryFallbackMessage)

    fun applyPreset(preset: RadioPreset) {
        if (isApplying) return
        val vm = currentViewModel
        if (vm.radioSnapshot() == null) {
            errorMessage = currentNotConnectedMessage
            return
        }
        isApplying = true
        errorMessage = null
        commitScope.launch {
            try {
                when (
                    val outcome = applyOnboardingPreset(
                        apply = { vm.applyRadioPreset(preset) },
                        onApplied = {
                            retryAlert.reset()
                            haptics.success()
                            vm.onboarding.complete()
                        },
                        errorText = { currentSettingsErrorText(it) },
                    )
                ) {
                    OnboardingPresetApply.Applied -> Unit
                    is OnboardingPresetApply.Retryable -> retryAlert.show(
                        message = outcome.message,
                        onRetry = { applyPreset(preset) },
                        onMaxRetriesExceeded = { errorMessage = currentRetryFallbackMessage },
                    )
                    is OnboardingPresetApply.Failed -> errorMessage = outcome.message
                }
            } finally {
                isApplying = false
            }
        }
    }

    PresetPickerContent(
        region = region,
        isApplying = isApplying,
        selectedPreset = selectedPreset,
        highlightedId = selectedId,
        byRegion = byRegion,
        hasMultiplePresets = presets.size > 1,
        rowHint = rowHint,
        onBack = { currentViewModel.onboarding.back() },
        onApply = { applyPreset(it) },
        onSkip = {
            if (!isApplying) {
                commitScope.launch {
                    haptics.success()
                    currentViewModel.onboarding.skipForNow()
                }
            }
        },
        onSelect = { preset -> viewModel.selectPresetId(preset.id) },
    )
    RetryAlert(retryAlert)
    errorMessage?.let { message ->
        AcknowledgedAlertDialog(
            title = stringResource(R.string.settings_alert_error_title),
            message = message,
            confirmLabel = stringResource(R.string.localizable_common_ok),
            onDismiss = { errorMessage = null },
        )
    }
}

@Composable
private fun PresetPickerContent(
    region: RegionSelection?,
    isApplying: Boolean,
    selectedPreset: RadioPreset?,
    highlightedId: String?,
    byRegion: Map<RadioRegion, List<RadioPreset>>,
    hasMultiplePresets: Boolean,
    rowHint: String,
    onBack: () -> Unit,
    onApply: (RadioPreset) -> Unit,
    onSkip: () -> Unit,
    onSelect: (RadioPreset) -> Unit,
) {
    OnboardingScaffold(
        onBack = onBack,
        primary = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
            ) {
                Button(
                    onClick = { selectedPreset?.let(onApply) },
                    enabled = !isApplying && selectedPreset != null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isApplying) {
                        FilledButtonProgress()
                    }
                    Text(
                        if (selectedPreset != null) {
                            stringResource(R.string.onboarding_preset_use, selectedPreset.name)
                        } else {
                            stringResource(R.string.onboarding_preset_continue)
                        },
                    )
                }
                OnboardingSkipForNow(enabled = !isApplying, onSkip = onSkip)
            }
        },
    ) {
        StepTitle(stringResource(R.string.onboarding_preset_title))
        StepSubtitle(
            if (region != null) {
                stringResource(
                    R.string.onboarding_preset_subtitle_recommended,
                    regionDisplayName(region),
                )
            } else {
                stringResource(R.string.onboarding_preset_subtitle_locale)
            },
        )
        Text(
            text = stringResource(R.string.settings_radio_regulations_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = MEDIUM_SPACING),
        )
        PresetRegionList(
            byRegion = byRegion,
            highlightedId = highlightedId,
            enabled = !isApplying,
            rowHint = rowHint,
            onSelect = onSelect,
        )
        if (hasMultiplePresets) {
            PresetDiscordHelp(
                source = stringResource(R.string.onboarding_preset_discord_help),
                modifier = Modifier.fillMaxWidth().padding(top = MEDIUM_SPACING),
            )
        }
    }
}

@Composable
private fun PresetDiscordHelp(source: String, modifier: Modifier = Modifier) {
    val parsed = remember(source) { markdownLinkDisplay(source) }
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(parsed, linkColor) {
        buildAnnotatedString {
            append(parsed.text)
            val url = parsed.url
            if (url != null && parsed.urlEnd > parsed.urlStart) {
                addStyle(
                    SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                    parsed.urlStart,
                    parsed.urlEnd,
                )
                addLink(LinkAnnotation.Url(url), parsed.urlStart, parsed.urlEnd)
            }
        }
    }
    Text(
        text = annotated,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier,
    )
}

@Composable
private fun PresetRegionList(
    byRegion: Map<RadioRegion, List<RadioPreset>>,
    highlightedId: String?,
    enabled: Boolean,
    rowHint: String,
    onSelect: (RadioPreset) -> Unit,
) {
    for (regionEntry in RadioRegion.entries) {
        val regionPresets = byRegion[regionEntry].orEmpty()
        if (regionPresets.isEmpty()) continue
        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(top = COMPACT_SPACING),
            title = regionEntry.displayName,
            applyHorizontalPadding = false,
        ) {
            for (preset in regionPresets) {
                row(key = preset.id) {
                    OnboardingPresetRow(
                        preset = preset,
                        selected = preset.id == highlightedId,
                        enabled = enabled,
                        onClickLabel = rowHint,
                        onSelect = { onSelect(preset) },
                    )
                }
            }
        }
    }
}

@Composable
private fun OnboardingPresetRow(
    preset: RadioPreset,
    selected: Boolean,
    enabled: Boolean,
    onClickLabel: String,
    onSelect: () -> Unit,
) {
    RadioPresetListItem(
        preset = preset,
        selected = selected,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClickLabel = onClickLabel, onClick = onSelect),
    )
}
