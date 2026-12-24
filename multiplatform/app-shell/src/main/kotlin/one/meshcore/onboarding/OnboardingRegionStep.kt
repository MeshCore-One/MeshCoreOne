package one.meshcore.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.backup.RegionSelection
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.map.regionDisplayName
import one.meshcore.settings.ui.RegionPickerRows
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.rememberAppHaptics

@Composable
internal fun RegionStep(viewModel: OnboardingViewModel) {
    val uiBridge = LocalActivityUiHost.current
    var resolved by remember { mutableStateOf<RegionSelection?>(null) }
    var isResolving by remember { mutableStateOf(true) }
    val showManualPicker by viewModel.showManualRegionPicker.collectAsStateWithLifecycle()
    var resolveAttempt by remember { mutableStateOf(0) }
    var pendingUserRetry by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val permissionState by uiBridge.permissions.state.collectAsStateWithLifecycle()
    val locationGranted = permissionState.isGranted(OnboardingPermission.LOCATION)
    val useMyLocationFailure = stringResource(R.string.onboarding_region_use_my_location_failure)

    LaunchedEffect(resolveAttempt, viewModel) {
        if (!locationGranted || showManualPicker) {
            isResolving = false
            return@LaunchedEffect
        }
        isResolving = true
        resolved = viewModel.resolveRegion()
        isResolving = false
        val wasUserRetry = pendingUserRetry
        pendingUserRetry = false
        if (resolved == null) {
            if (wasUserRetry) errorMessage = useMyLocationFailure
            viewModel.setShowManualRegionPicker(true)
        }
    }

    var lastLocationGranted by remember { mutableStateOf(locationGranted) }
    LaunchedEffect(locationGranted) {
        if (locationGranted != lastLocationGranted) {
            lastLocationGranted = locationGranted
            resolveAttempt += 1
        }
    }

    val onUseMyLocation = {
        resolved = null
        viewModel.setShowManualRegionPicker(false)
        isResolving = true
        errorMessage = null
        pendingUserRetry = true
        resolveAttempt += 1
    }

    val detected = resolved
    when {
        showManualPicker || !locationGranted -> RegionManualState(
            vm = viewModel.onboarding,
            commitScope = viewModel.viewModelScope,
            onUseMyLocation = onUseMyLocation.takeIf { locationGranted },
        )
        detected != null -> RegionDetectedState(
            vm = viewModel.onboarding,
            commitScope = viewModel.viewModelScope,
            region = detected,
            onChooseAnother = { viewModel.setShowManualRegionPicker(true) },
        )
        isResolving -> RegionResolvingState(
            vm = viewModel.onboarding,
            commitScope = viewModel.viewModelScope,
        )
        else -> RegionManualState(
            vm = viewModel.onboarding,
            commitScope = viewModel.viewModelScope,
            onUseMyLocation = onUseMyLocation.takeIf { locationGranted },
        )
    }
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = { errorMessage = null })
    }
}

@Composable
private fun RegionResolvingState(vm: OnboardingStateStore, commitScope: CoroutineScope) {
    val onSkip = rememberRegionSkip(vm, commitScope)
    OnboardingScaffold(
        onBack = { vm.back() },
        primary = { OnboardingSkipForNow(onSkip = onSkip) },
    ) {
        StepTitle(stringResource(R.string.onboarding_region_title))
        StepSubtitle(stringResource(R.string.onboarding_region_subtitle))
        Spacer(Modifier.size(LARGE_SPACING))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
        ) {
            CircularProgressIndicator()
            Text(
                text = stringResource(R.string.onboarding_region_resolving),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RegionDetectedState(
    vm: OnboardingStateStore,
    commitScope: CoroutineScope,
    region: RegionSelection,
    onChooseAnother: () -> Unit,
) {
    val haptics = rememberAppHaptics()
    val onSkip = rememberRegionSkip(vm, commitScope)
    OnboardingScaffold(
        onBack = { vm.back() },
        primary = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
            ) {
                Button(
                    onClick = {
                        commitScope.launch {
                            vm.commitRegion(region)
                            haptics.success()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.onboarding_region_use_this_region))
                }
                OnboardingSkipForNow(onSkip = onSkip)
            }
        },
    ) {
        StepTitle(stringResource(R.string.onboarding_region_title))
        StepSubtitle(stringResource(R.string.onboarding_region_subtitle))
        Spacer(Modifier.size(LARGE_SPACING))
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(CONTENT_PADDING),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(COMPACT_SPACING),
            ) {
                Text(
                    text = stringResource(R.string.onboarding_region_detected_tag),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = regionDisplayName(region),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.onboarding_region_detected_source),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            OutlinedButton(onClick = onChooseAnother) {
                Text(stringResource(R.string.onboarding_region_choose_another))
            }
        }
    }
}

@Composable
private fun RegionManualState(
    vm: OnboardingStateStore,
    commitScope: CoroutineScope,
    onUseMyLocation: (() -> Unit)? = null,
) {
    val haptics = rememberAppHaptics()
    var selection by remember { mutableStateOf<RegionSelection?>(null) }
    val onSkip = rememberRegionSkip(vm, commitScope)

    OnboardingScaffold(
        onBack = { vm.back() },
        primary = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
            ) {
                Button(
                    onClick = {
                        val region = selection ?: return@Button
                        commitScope.launch {
                            vm.commitRegion(region)
                            haptics.success()
                        }
                    },
                    enabled = selection != null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.onboarding_region_continue))
                }
                OnboardingSkipForNow(onSkip = onSkip)
            }
        },
    ) {
        StepTitle(stringResource(R.string.onboarding_region_title))
        StepSubtitle(stringResource(R.string.onboarding_region_subtitle))
        if (onUseMyLocation != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                FilledTonalButton(onClick = onUseMyLocation) {
                    Text(stringResource(R.string.onboarding_region_use_my_location))
                }
            }
        }
        PreferenceHubCard(applyHorizontalPadding = false) {
            RegionPickerRows(
                selection = selection,
                onSelectionChange = { selection = it },
            )
        }
    }
}

@Composable
private fun rememberRegionSkip(vm: OnboardingStateStore, commitScope: CoroutineScope): () -> Unit {
    val haptics = rememberAppHaptics()
    val current by rememberUpdatedState(vm)
    return {
        commitScope.launch {
            haptics.success()
            current.skipForNow()
        }
    }
}
