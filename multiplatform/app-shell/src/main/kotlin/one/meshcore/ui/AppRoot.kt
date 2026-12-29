package one.meshcore.ui

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import one.meshcore.billing.EntitlementStore
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.PendingChatScroll
import one.meshcore.chat.ui.rememberTimestampFormatter
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.StatusPillState
import one.meshcore.core.resources.R
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.dismissSavedHistory
import one.meshcore.navigation.popModal
import one.meshcore.navigation.pushModal
import one.meshcore.navigation.removeModal
import one.meshcore.navigation.selectSetting
import one.meshcore.navigation.selectTab
import one.meshcore.onboarding.OnboardingFlow
import one.meshcore.settings.settingsDestinationReadsRadio
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.theme.AppTheme
import one.meshcore.theme.AppearancePreferencesStore
import one.meshcore.theme.LocalAppTheme
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.theme.SystemBarAppearance
import one.meshcore.theme.ThemeAccess
import one.meshcore.theme.ThemeRegistry
import one.meshcore.theme.platformDynamicColorHandlesContrast
import one.meshcore.theme.platformDynamicColorScheme
import one.meshcore.theme.resolveAppIsDark
import one.meshcore.theme.withHighContrast
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.meshseq.LocalMeshSeqPlayback
import one.meshcore.ui.meshseq.MeshSeqPlaybackController

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppRoot(
    modifier: Modifier = Modifier,
    initialOnboardingComplete: Boolean? = null,
    waitForExternalOnboardingState: Boolean = false,
    viewModel: AppRootViewModel = metroViewModel(),
) {
    val uiBridge = LocalActivityUiHost.current
    val schemePref = viewModel.appearancePreferences?.colorScheme?.collectAsStateWithLifecycle()?.value
        ?: AppColorSchemePreference.SYSTEM
    val themeId = rememberAccessibleThemeId(
        appearance = viewModel.appearancePreferences,
        entitlements = viewModel.entitlementStore,
        billingEnabled = viewModel.billingEnabled,
    )
    val appTheme = remember(themeId) { ThemeRegistry.byId(themeId) }
    val systemDark = isSystemInDarkTheme()
    val useDark = resolveAppIsDark(schemePref, systemDark, appTheme.forceDark)
    val mapColorScheme = viewModel.mapDisplayPreferences?.mapColorScheme?.collectAsStateWithLifecycle()?.value
        ?: AppColorSchemePreference.SYSTEM
    val networkOffline = shellNetworkOffline(viewModel)
    val highContrast = rememberHighContrast()
    val reduceMotion = rememberPlatformReduceMotion()
    val dynamicScheme = if (themeId == AppTheme.DEFAULT_ID) {
        platformDynamicColorScheme(useDark)
    } else {
        null
    }
    val colorScheme = remember(themeId, useDark, highContrast, dynamicScheme) {
        dynamicScheme?.let {
            if (highContrast && !platformDynamicColorHandlesContrast()) it.withHighContrast(useDark) else it
        } ?: appTheme.materialColorScheme(useDark, highContrast)
    }
    SystemBarAppearance(useDark)
    CompositionLocalProvider(
        LocalTimestampFormatter provides rememberTimestampFormatter(),
        LocalAppTheme provides appTheme,
        LocalUseDarkTheme provides useDark,
        LocalMapColorSchemePreference provides mapColorScheme,
        LocalMapOffline provides networkOffline,
        LocalHighContrast provides highContrast,
        LocalReduceMotion provides reduceMotion,
        LocalShareImageBytes provides uiBridge::shareImageBytes,
        LocalMeshSeqPlayback provides viewModel.meshSeqPlayback,
    ) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = if (reduceMotion) MotionScheme.standard() else MotionScheme.expressive(),
        ) {
            Surface(
                modifier = modifier
                    .fillMaxSize()
                    .semantics { testTagsAsResourceId = true },
                color = MaterialTheme.colorScheme.background,
            ) {
                val resolvedInitial by viewModel.initialOnboardingComplete.collectAsStateWithLifecycle()
                val onboardingDone by viewModel.onboarding.completed.collectAsStateWithLifecycle()
                val effectiveInitial = if (waitForExternalOnboardingState) {
                    initialOnboardingComplete
                } else {
                    initialOnboardingComplete ?: resolvedInitial
                }
                if (effectiveInitial != null || (!waitForExternalOnboardingState && onboardingDone)) {
                    val showOnboarding = !((effectiveInitial ?: false) || onboardingDone)
                    Crossfade(targetState = showOnboarding, label = "root") { onboarding ->
                        if (onboarding) {
                            OnboardingFlow()
                        } else {
                            MainShellWithChrome(viewModel)
                        }
                    }
                    ConnectionAlertDialog(viewModel)

                    MeshSeqPlaybackErrorDialog(viewModel.meshSeqPlayback)

                    WhatsNewDialogHost(viewModel, showOnboarding)
                }
            }
        }
    }
}

@Composable
private fun ConnectionStateAnnouncer(connectionState: RadioConnectionState) {
    val announcer = rememberAccessibilityAnnouncer()
    val lost = stringResource(R.string.localizable_accessibility_connection_device_connection_lost)
    val reconnected = stringResource(R.string.localizable_accessibility_connection_device_reconnected)
    val previous = remember { mutableStateOf(connectionState) }
    LaunchedEffect(connectionState) {
        val was = previous.value
        previous.value = connectionState
        when {
            isConnectionLost(was, connectionState) -> announcer.announce(lost)
            isDeviceReconnected(was, connectionState) -> announcer.announce(reconnected)
        }
    }
}

@Composable
private fun rememberAccessibleThemeId(
    appearance: AppearancePreferencesStore?,
    entitlements: EntitlementStore?,
    billingEnabled: Boolean,
): String {
    val selectedThemeId = appearance?.selectedThemeId?.collectAsStateWithLifecycle()?.value ?: AppTheme.DEFAULT_ID
    val ownedProducts = entitlements?.ownedProducts?.collectAsStateWithLifecycle()?.value.orEmpty()
    // Collected, not just read: a query that answers "nothing owned" leaves the owned set unchanged,
    // so this flag is the only signal that the revert may now run.
    val entitlementsAuthoritative = entitlements?.isAuthoritative?.collectAsStateWithLifecycle()?.value ?: true
    val themeId = ThemeAccess.resolveAccessibleThemeId(selectedThemeId, entitlements, billingEnabled)
    val announcer = rememberAccessibilityAnnouncer()
    val revertedMessage = stringResource(R.string.settings_appearance_accessibility_theme_reverted)
    LaunchedEffect(selectedThemeId, ownedProducts, entitlementsAuthoritative, billingEnabled) {
        if (ThemeAccess.persistAccessibleThemeId(selectedThemeId, entitlements, appearance, billingEnabled)) {
            announcer.announce(revertedMessage)
        }
    }
    return themeId
}

@Composable
private fun MainShellWithChrome(viewModel: AppRootViewModel) {
    val scope = rememberCoroutineScope()
    val uiBridge = LocalActivityUiHost.current
    val selectedTab by viewModel.coordinator.selectedTab.collectAsStateWithLifecycle()
    val modalStack by viewModel.coordinator.modalStack.collectAsStateWithLifecycle()
    val selectedSetting by viewModel.coordinator.selectedSetting.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel.coordinator, viewModel.nodeConfigImportWorkspace) {
        combine(viewModel.coordinator.selectedTab, viewModel.coordinator.selectedSetting) { _, _ -> Unit }.collect {
            viewModel.nodeConfigImportWorkspace?.retireIfDestinationChanged()
        }
    }

    val settingsReadsAllowed by viewModel.settingsStartupReadsAllowed.collectAsStateWithLifecycle()
    LaunchedEffect(selectedSetting, settingsReadsAllowed) {
        if (settingsReadsAllowed && settingsDestinationReadsRadio(selectedSetting)) {
            viewModel.radioSettingsController?.refreshDeviceSettings()
        }
    }

    val showsIndicator = selectedTab.showsConnectionIndicator

    val showConnectPicker by viewModel.shouldShowConnectPicker.collectAsStateWithLifecycle()
    LaunchedEffect(showConnectPicker) {
        if (showConnectPicker) {
            viewModel.coordinator.pushModal(RadioConnectEntry.sheet)
            viewModel.connectionUi?.consumeConnectPicker()
        }
    }
    val onLinkTap: (LinkTarget) -> Unit = remember(scope, viewModel, uiBridge) {
        { target -> scope.handleShellLinkTap(target, viewModel, uiBridge) }
    }
    val overlayNavigator = remember(viewModel.coordinator) {
        ShellOverlayNavigator(
            push = viewModel.coordinator::pushModal,
            pop = { viewModel.coordinator.popModal() },
            remove = viewModel.coordinator::removeModal,
        )
    }
    val pendingChatScroll = remember(viewModel.coordinator) { coordinatorChatScroll(viewModel.coordinator) }
    val dockedStatusBanner = remember(viewModel) {
        ShellStatusBanner {
            val bannerState by viewModel.statusPill.collectAsStateWithLifecycle()
            if (bannerState is StatusPillState.Disconnected || bannerState is StatusPillState.Failed) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = DOCKED_PILL_VERTICAL_PADDING),
                    contentAlignment = Alignment.Center,
                ) {
                    StatusPill(
                        state = bannerState,
                        onDisconnectedTap = { viewModel.coordinator.pushModal(RadioConnectEntry.sheet) },
                        announce = false,
                    )
                }
            }
        }
    }
    val onConnect = remember(viewModel) { { viewModel.coordinator.pushModal(RadioConnectEntry.sheet) } }
    ShellConnectionChromeHost(
        viewModel = viewModel,
        visible = showsIndicator,
        scope = scope,
        onConnect = onConnect,
    ) {
        val snackbarHostState = remember { SnackbarHostState() }
        val inlineCoverHostState = remember { ShellInlineCoverHostState() }
        var bottomBarHeightPx by remember { mutableIntStateOf(0) }
        val watchlistBoard: @Composable () -> Unit = remember(viewModel.coordinator) {
            { ShellWatchlistBoard(viewModel.coordinator) }
        }
        CompositionLocalProvider(
            LocalShellOverlayNavigator provides overlayNavigator,
            LocalShellModalActive provides (modalStack.isNotEmpty() || inlineCoverHostState.hasEntries),
            LocalShellSnackbarHostState provides snackbarHostState,
            LocalShellInlineCoverHost provides inlineCoverHostState,
            LocalShellStatusBanner provides dockedStatusBanner,
            LocalWatchlistBoard provides watchlistBoard,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                ShellStatusAnnouncementHost(viewModel)
                ShellAppShellHost(
                    viewModel = viewModel,
                    pendingChatScroll = pendingChatScroll,
                    onLinkTap = onLinkTap,
                    onBottomBarHeightChange = { bottomBarHeightPx = it },
                )

                ShellDeviceMenuCoachMarkOverlay(
                    viewModel = viewModel,
                    showsIndicator = showsIndicator,
                    scope = scope,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .displayCutoutPadding()
                        .padding(top = COACH_MARK_TOP_INSET, end = COACH_MARK_END_INSET),
                )

                ShellModalHost(
                    viewModel = viewModel,
                    modalStack = modalStack,
                    onLinkTap = onLinkTap,
                )

                ShellInlineCoverHost(inlineCoverHostState)

                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .windowInsetsPadding(
                            WindowInsets.ime
                                .union(WindowInsets.navigationBars)
                                .union(WindowInsets(bottom = bottomBarHeightPx)),
                        ),
                )
            }
        }
    }
}

@Composable
private fun ShellConnectionChromeHost(
    viewModel: AppRootViewModel,
    visible: Boolean,
    scope: CoroutineScope,
    onConnect: () -> Unit,
    content: @Composable () -> Unit,
) {
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val transportType by viewModel.transportType.collectAsStateWithLifecycle()
    val battery by viewModel.battery.collectAsStateWithLifecycle()
    val batteryOcvArray by viewModel.batteryOcvArray.collectAsStateWithLifecycle()
    val nodeName by viewModel.localNodeName.collectAsStateWithLifecycle()
    val clientRepeat by viewModel.radioClientRepeat.collectAsStateWithLifecycle()
    ConnectionStateAnnouncer(connectionState)
    val onDisconnect = remember(scope, viewModel) {
        { scope.launchDisconnectAction { viewModel.actions.disconnect() } }
    }
    val onSendAdvert: suspend (Boolean) -> SendAdvertShortcutOutcome = remember(viewModel) {
        { flood -> viewModel.actions.sendAdvert(flood) }
    }
    val onAdvancedSettings = remember(viewModel) {
        {
            viewModel.coordinator.selectTab(AppTab.SETTINGS)
            viewModel.coordinator.selectSetting(SettingsDestination.Device.Advanced)
        }
    }
    val connectionChrome = remember(
        visible,
        connectionState,
        transportType,
        battery,
        batteryOcvArray,
        nodeName,
        clientRepeat,
        onConnect,
        onDisconnect,
        onSendAdvert,
        onAdvancedSettings,
    ) {
        ShellConnectionChromeState(
            visible = visible,
            connectionState = connectionState,
            transportType = transportType,
            battery = battery,
            batteryOcvArray = batteryOcvArray,
            nodeName = nodeName,
            clientRepeat = clientRepeat,
            onConnect = onConnect,
            onDisconnect = onDisconnect,
            onChangeDevice = onConnect,
            onSendAdvert = onSendAdvert,
            onAdvancedSettings = onAdvancedSettings,
        )
    }
    CompositionLocalProvider(
        LocalShellConnectionChrome provides connectionChrome,
        content = content,
    )
}

@Composable
private fun ShellAppShellHost(
    viewModel: AppRootViewModel,
    pendingChatScroll: PendingChatScroll,
    onLinkTap: (LinkTarget) -> Unit,
    onBottomBarHeightChange: (Int) -> Unit,
) {
    val unread by viewModel.unreadCount.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isDeviceConnected = connectionState.isReady
    AppShell(
        coordinator = viewModel.coordinator,
        unreadCount = unread,
        onBottomBarHeightChange = onBottomBarHeightChange,
        isDeviceConnected = isDeviceConnected,
        nodesContent = { ShellNodesTab(viewModel.coordinator) },
        chatsContent = { ShellChatsTab(viewModel.coordinator) },
        chatDetailContent = { route ->
            ShellChatDetail(route, viewModel.coordinator, pendingChatScroll, onLinkTap)
        },
        contactDetailContent = { contact, fromDirectChat ->
            ShellContactDetail(contact, fromDirectChat, viewModel.coordinator, viewModel)
        },
        toolsContent = { ShellToolsTab() },
        mapContent = { ShellMapTab(viewModel.coordinator) },
        settingsContent = { ShellSettingsTab(viewModel.coordinator, isDeviceConnected) },
        toolDetailContent = { tool -> ShellToolsDetailTab(tool) },
        settingDetailContent = { setting ->
            ShellSettingsDetailTab(
                setting = setting,
                coordinator = viewModel.coordinator,
                isDeviceConnected = isDeviceConnected,
            )
        },
        discoveryContent = { ShellDiscoveryPane(viewModel.coordinator) },
        blockedContactsContent = { ShellBlockedContactsPane(viewModel.coordinator) },
        watchlistContent = { ShellWatchlistBoard(viewModel.coordinator) },
        savedHistoryContent = { contact, _ ->
            ContactSavedHistoryPane(
                contact = contact,
                onDismiss = viewModel.coordinator::dismissSavedHistory,
                rootViewModel = viewModel,
            )
        },
    )
}

@Composable
private fun ShellStatusAnnouncementHost(viewModel: AppRootViewModel) {
    val pill by viewModel.statusPill.collectAsStateWithLifecycle()
    StatusPillAnnouncement(pill)
}

@Composable
private fun ShellDeviceMenuCoachMarkOverlay(
    viewModel: AppRootViewModel,
    showsIndicator: Boolean,
    scope: CoroutineScope,
    modifier: Modifier = Modifier,
) {
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    DeviceMenuCoachMark(
        connectionState = connectionState,
        coachMarkStore = viewModel.coachMarkStore,
        showsIndicator = showsIndicator,
        scope = scope,
        modifier = modifier,
    )
}

@Composable
private fun ConnectionAlertDialog(viewModel: AppRootViewModel) {
    val alert by viewModel.connectionAlert.collectAsStateWithLifecycle()
    alert?.let {
        ConnectionAlertContent(
            alert = it,
            actions = viewModel.actions,
            onDismiss = viewModel.actions::dismissAlert,
            commitScope = viewModel.viewModelScope,
        )
    }
}

@Composable
private fun MeshSeqPlaybackErrorDialog(playback: MeshSeqPlaybackController?) {
    val controller = playback ?: return
    val state by controller.state.collectAsStateWithLifecycle()
    val errorMessage = state.errorMessage ?: return
    AcknowledgedAlertDialog(
        title = stringResource(R.string.settings_alert_error_title),
        message = errorMessage,
        confirmLabel = stringResource(R.string.localizable_common_ok),
        onDismiss = controller::clearError,
    )
}

private val DOCKED_PILL_VERTICAL_PADDING = 4.dp

private val COACH_MARK_TOP_INSET = 64.dp
private val COACH_MARK_END_INSET = 8.dp
