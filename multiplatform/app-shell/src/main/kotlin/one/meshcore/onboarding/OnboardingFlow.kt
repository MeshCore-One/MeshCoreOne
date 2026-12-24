package one.meshcore.onboarding

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.launch
import one.meshcore.core.resources.R
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionUiState
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.NavigateBackIconButton
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberReduceMotion

@Composable
fun OnboardingFlow(modifier: Modifier = Modifier, viewModel: OnboardingViewModel = metroViewModel()) {
    val vm = viewModel.onboarding
    val path by vm.path.collectAsStateWithLifecycle()
    val step = path.lastOrNull()
    val canGoBack = path.isNotEmpty()
    val onboardingBackState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = onboardingBackState,
        isBackEnabled = canGoBack,
        onBackCompleted = { vm.back() },
    )

    val reduceMotion = rememberReduceMotion()
    Surface(
        modifier = modifier.fillMaxSize().testTag(ONBOARDING_ROOT_TEST_TAG),
        color = MaterialTheme.colorScheme.background,
    ) {
        AnimatedContent(
            targetState = step,
            transitionSpec = {
                if (reduceMotion) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    fadeIn() togetherWith fadeOut()
                }
            },
            label = "onboardingStep",
        ) { current ->
            when (current) {
                null, OnboardingStep.WELCOME -> WelcomeStep(vm)
                OnboardingStep.PERMISSIONS -> PermissionsStep(viewModel)
                OnboardingStep.PAIR -> PairStep(viewModel)
                OnboardingStep.REGION -> RegionStep(viewModel)
                OnboardingStep.PRESET -> PresetStep(viewModel)
            }
        }
    }
}

@Composable
internal fun OnboardingScaffold(onBack: (() -> Unit)?, primary: @Composable () -> Unit, body: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = ONBOARDING_CONTENT_MAX_WIDTH)
                .fillMaxWidth()
                .fillMaxHeight()
                .padding(CONTENT_PADDING),
        ) {
            if (onBack != null) {
                NavigateBackIconButton(onClick = onBack)
            } else {
                Spacer(Modifier.size(HEADER_TOP_PADDING))
            }
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(CARD_SPACING),
            ) {
                body()
            }
            Spacer(Modifier.size(MEDIUM_SPACING))
            primary()
        }
    }
}

@Composable
internal fun OnboardingSkipForNow(enabled: Boolean = true, onSkip: () -> Unit) {
    OutlinedButton(
        onClick = onSkip,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.onboarding_skip_for_now))
    }
}

@Composable
private fun WelcomeStep(vm: OnboardingStateStore) {
    OnboardingScaffold(
        onBack = null,
        primary = {
            Button(
                onClick = { vm.start() },
                modifier = Modifier.fillMaxWidth().testTag(ONBOARDING_GET_STARTED_TAG),
            ) {
                Text(stringResource(R.string.onboarding_welcome_get_started))
            }
        },
    ) {
        Spacer(Modifier.size(LARGE_SPACING))
        MeshAnimationView()
        Spacer(Modifier.size(LARGE_SPACING))
        StepTitle(stringResource(R.string.onboarding_welcome_title))
        StepSubtitle(stringResource(R.string.onboarding_welcome_subtitle))
    }
}

@Composable
private fun PermissionsStep(viewModel: OnboardingViewModel) {
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val uiBridge = LocalActivityUiHost.current
    val permissions = uiBridge.permissions
    val state by permissions.state.collectAsStateWithLifecycle()

    var grantedCount by remember { mutableStateOf(state.granted.size) }
    LaunchedEffect(state.granted.size) {
        if (state.granted.size > grantedCount) haptics.success()
        grantedCount = state.granted.size
    }

    OnboardingScaffold(
        onBack = { viewModel.onboarding.back() },
        primary = {
            Button(
                onClick = { scope.launch { viewModel.onboarding.advance(OnboardingStep.PERMISSIONS) } },
                modifier = Modifier.fillMaxWidth().testTag(ONBOARDING_PERMISSIONS_CONTINUE_TAG),
            ) {
                Text(stringResource(R.string.onboarding_permissions_continue))
            }
        },
    ) {
        StepTitle(stringResource(R.string.android_onboarding_permissions_title))
        StepSubtitle(stringResource(R.string.android_onboarding_permissions_subtitle))
        PermissionCard(
            state = state,
            permission = OnboardingPermission.NOTIFICATIONS,
            title = R.string.onboarding_permissions_notifications_title,
            description = R.string.onboarding_permissions_notifications_description,
            onRequest = { permissions.request(OnboardingPermission.NOTIFICATIONS) },
            onOpenSettings = uiBridge::openAppSettings,
        )
        PermissionCard(
            state = state,
            permission = OnboardingPermission.LOCATION,
            title = R.string.onboarding_permissions_location_title,
            description = R.string.onboarding_permissions_location_description,
            onRequest = { permissions.request(OnboardingPermission.LOCATION) },
            onOpenSettings = uiBridge::openAppSettings,
        )
        PermissionCard(
            state = state,
            permission = OnboardingPermission.BLUETOOTH,
            title = R.string.android_onboarding_permissions_bluetooth_title,
            description = R.string.android_onboarding_permissions_bluetooth_description,
            onRequest = { permissions.request(OnboardingPermission.BLUETOOTH) },
            onOpenSettings = uiBridge::openAppSettings,
        )
    }
}

@Composable
private fun PermissionCard(
    state: PermissionUiState,
    permission: OnboardingPermission,
    @StringRes title: Int,
    @StringRes description: Int,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val granted = state.isGranted(permission)
    // Asked and refused: the system prompt will silently no-op, so route to system Settings instead.
    val denied = !granted && permission in state.determined
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(CONTENT_PADDING),
            verticalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
            ) {
                Icon(
                    painter = painterResource(permissionLeadingIcon(permission)),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(COMPACT_SPACING)) {
                    Text(
                        text = stringResource(title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (onboardingPermissionIsOptional(permission)) {
                        Text(
                            text = stringResource(R.string.onboarding_permissions_optional),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = stringResource(description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (granted) {
                    Icon(
                        painter = painterResource(AppIcons.CheckCircle),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (!granted) {
                if (denied) {
                    Button(
                        onClick = onOpenSettings,
                        modifier = Modifier.fillMaxWidth().heightIn(min = MIN_HIT_TARGET),
                    ) {
                        Text(stringResource(R.string.onboarding_permissions_open_settings))
                    }
                } else {
                    FilledTonalButton(
                        onClick = onRequest,
                        modifier = Modifier.fillMaxWidth().heightIn(min = MIN_HIT_TARGET),
                    ) {
                        Text(
                            stringResource(
                                if (permission == OnboardingPermission.BLUETOOTH) {
                                    R.string.android_ble_scan_allow
                                } else {
                                    R.string.onboarding_permissions_request
                                },
                            ),
                        )
                    }
                }
            }
        }
    }
}

private fun permissionLeadingIcon(permission: OnboardingPermission) = when (permission) {
    OnboardingPermission.NOTIFICATIONS -> AppIcons.Notifications
    OnboardingPermission.LOCATION -> AppIcons.LocationOn
    OnboardingPermission.BLUETOOTH -> AppIcons.Bluetooth
    OnboardingPermission.CAMERA -> AppIcons.QrCodeScanner
}

@Composable
internal fun StepTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.headlineMedium,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun StepSubtitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

internal val HERO_SIZE = 130.dp
internal val HERO_ICON_SIZE = 64.dp
internal val CONTENT_PADDING = 20.dp

internal val ONBOARDING_CONTENT_MAX_WIDTH = 840.dp
internal val CARD_SPACING = 16.dp
internal val LARGE_SPACING = 24.dp
internal val MEDIUM_SPACING = 12.dp
internal val COMPACT_SPACING = 4.dp
internal val HEADER_TOP_PADDING = 40.dp
internal val MIN_HIT_TARGET = 48.dp
private const val ONBOARDING_ROOT_TEST_TAG = "onboarding_root"
private const val ONBOARDING_GET_STARTED_TAG = "onboarding_get_started"
private const val ONBOARDING_PERMISSIONS_CONTINUE_TAG = "onboarding_permissions_continue"

internal fun onboardingPermissionIsOptional(permission: OnboardingPermission): Boolean =
    permission != OnboardingPermission.BLUETOOTH
