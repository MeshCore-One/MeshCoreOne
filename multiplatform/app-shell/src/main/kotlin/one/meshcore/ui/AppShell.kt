package one.meshcore.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigation3.rememberListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldLayout
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.NavigationBackHandler
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberNavigationEventState
import androidx.navigation3.scene.rememberSceneState
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventTransitionState
import androidx.window.core.layout.WindowSizeClass
import one.meshcore.chat.ui.LocalInteractivePopActive
import one.meshcore.chat.ui.rememberImeVisible
import one.meshcore.core.resources.R
import one.meshcore.layout.SidebarLayout
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.navigation.NavKey
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.ToolSelection
import one.meshcore.navigation.displayContentKey
import one.meshcore.navigation.displayContentTab
import one.meshcore.navigation.handleSystemBack
import one.meshcore.navigation.popToRoot
import one.meshcore.navigation.selectTab
import one.meshcore.navigation.setSidebarWide
import one.meshcore.navigation.shellTabNavStack

internal val LocalShellModalActive = compositionLocalOf { false }

@Immutable
data class AppShellSlots(
    val nodesContent: (@Composable () -> Unit)? = null,
    val chatsContent: (@Composable () -> Unit)? = null,
    val chatDetailContent: (@Composable (ChatRoute) -> Unit)? = null,
    val contactDetailContent: (@Composable (contact: ContactRef, fromDirectChat: Boolean) -> Unit)? = null,
    val toolsContent: (@Composable () -> Unit)? = null,
    val settingsContent: (@Composable () -> Unit)? = null,
    val mapContent: (@Composable () -> Unit)? = null,
    val toolDetailContent: (@Composable (ToolSelection) -> Unit)? = null,
    val settingDetailContent: (@Composable (SettingsDestination) -> Unit)? = null,
    val discoveryContent: (@Composable () -> Unit)? = null,
    val blockedContactsContent: (@Composable () -> Unit)? = null,
    val watchlistContent: (@Composable () -> Unit)? = null,
    val savedHistoryContent: (@Composable (contact: ContactRef, fromDirectChat: Boolean) -> Unit)? = null,
)

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun AppShell(
    coordinator: NavigationCoordinator,
    modifier: Modifier = Modifier,
    unreadCount: Int = 0,
    windowAdaptiveInfo: WindowAdaptiveInfo = currentWindowAdaptiveInfoV2(),
    nodesContent: (@Composable () -> Unit)? = null,
    chatsContent: (@Composable () -> Unit)? = null,
    chatDetailContent: (@Composable (ChatRoute) -> Unit)? = null,
    contactDetailContent: (@Composable (contact: ContactRef, fromDirectChat: Boolean) -> Unit)? = null,
    toolsContent: (@Composable () -> Unit)? = null,
    settingsContent: (@Composable () -> Unit)? = null,
    mapContent: (@Composable () -> Unit)? = null,
    toolDetailContent: (@Composable (ToolSelection) -> Unit)? = null,
    settingDetailContent: (@Composable (SettingsDestination) -> Unit)? = null,
    discoveryContent: (@Composable () -> Unit)? = null,
    blockedContactsContent: (@Composable () -> Unit)? = null,
    watchlistContent: (@Composable () -> Unit)? = null,
    savedHistoryContent: (@Composable (contact: ContactRef, fromDirectChat: Boolean) -> Unit)? = null,
    onBottomBarHeightChange: (Int) -> Unit = {},
    isDeviceConnected: Boolean = true,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.background,
    ) {
        val constrainReadableWidth = windowAdaptiveInfo.windowSizeClass.isWidthAtLeastBreakpoint(
            READABLE_DETAIL_MIN_WINDOW_DP,
        )
        val adaptive = resolveAppShellAdaptiveConfig(windowAdaptiveInfo)
        LaunchedEffect(adaptive.isWide) { coordinator.setSidebarWide(adaptive.isWide) }

        val currentTab by coordinator.selectedTab.collectAsStateWithLifecycle()
        val tabBarVisible by coordinator.tabBarVisible.collectAsStateWithLifecycle()
        val isSidebarTiled by coordinator.isSidebarTiled.collectAsStateWithLifecycle()
        val backStacks by coordinator.backStacks.collectAsStateWithLifecycle()
        val selectedTool by coordinator.selectedTool.collectAsStateWithLifecycle()
        val selectedSetting by coordinator.selectedSetting.collectAsStateWithLifecycle()
        val showingWatchlist by coordinator.nodesShowingWatchlist.collectAsStateWithLifecycle()
        val showingDiscovery by coordinator.nodesShowingDiscovery.collectAsStateWithLifecycle()
        val reduceMotion = rememberReduceMotion()
        val motionSpecs = rememberShellMotionSpecs()
        val layoutDirection = LocalLayoutDirection.current
        val imeVisible = if (!adaptive.useNavigationRail && tabBarVisible) rememberImeVisible() else false

        val isWide = adaptive.isWide
        val showListDetail = isWide &&
            currentTab != AppTab.MAP &&
            isSidebarTiled
        val onSelectTab: (AppTab) -> Unit = { tab ->
            if (tab == currentTab) coordinator.popToRoot(tab) else coordinator.selectTab(tab)
        }
        val layoutType = shellLayoutType(adaptive.useNavigationRail, tabBarVisible, imeVisible)
        val directive = shellPaneDirective(adaptive.baseDirective, adaptive.hasHinge, showListDetail)
        val listDetailStrategy = rememberListDetailSceneStrategy<NavKey>(
            shouldHandleSinglePaneLayout = false,
            directive = directive,
        )

        val slots = remember(
            nodesContent,
            chatsContent,
            chatDetailContent,
            contactDetailContent,
            toolsContent,
            settingsContent,
            mapContent,
            toolDetailContent,
            settingDetailContent,
            discoveryContent,
            blockedContactsContent,
            watchlistContent,
            savedHistoryContent,
        ) {
            AppShellSlots(
                nodesContent = nodesContent,
                chatsContent = chatsContent,
                chatDetailContent = chatDetailContent,
                contactDetailContent = contactDetailContent,
                toolsContent = toolsContent,
                settingsContent = settingsContent,
                mapContent = mapContent,
                toolDetailContent = toolDetailContent,
                settingDetailContent = settingDetailContent,
                discoveryContent = discoveryContent,
                blockedContactsContent = blockedContactsContent,
                watchlistContent = watchlistContent,
                savedHistoryContent = savedHistoryContent,
            )
        }

        NavigationSuiteScaffoldLayout(
            navigationSuite = {
                ShellNavigationSuiteBar(
                    layoutType = layoutType,
                    currentTab = currentTab,
                    unreadCount = unreadCount,
                    onSelectTab = onSelectTab,
                    onBottomBarHeightChange = onBottomBarHeightChange,
                )
            },
            layoutType = layoutType,
        ) {
            val entries = rememberActiveShellEntries(
                isWide = isWide,
                constrainReadableWidth = isWide && constrainReadableWidth,
                currentTab = currentTab,
                showListDetail = showListDetail,
                backStacks = backStacks,
                selectedTool = selectedTool,
                showingWatchlist = showingWatchlist,
                showingDiscovery = showingDiscovery,
                slots = slots,
            )

            val onBack: () -> Unit = { coordinator.handleSystemBack(isDeviceConnected = isDeviceConnected) }
            val sceneState = rememberSceneState(
                entries = entries,
                sceneStrategies = listOf(listDetailStrategy, SinglePaneSceneStrategy()),
                onBack = onBack,
            )
            val navigationEventState = rememberNavigationEventState(sceneState)
            if (!LocalShellModalActive.current) {
                NavigationBackHandler(
                    sceneState = sceneState,
                    state = navigationEventState,
                    onBackCompleted = onBack,
                )
                val listDetailBackState = androidx.navigationevent.compose.rememberNavigationEventState(
                    NavigationEventInfo.None,
                )
                androidx.navigationevent.compose.NavigationBackHandler(
                    state = listDetailBackState,
                    isBackEnabled = sceneState.currentScene.previousEntries.isEmpty() && entries.size > 1,
                    onBackCompleted = onBack,
                )
            }
            val interactivePopActive = LocalInteractivePopActive.current ||
                navigationEventState.transitionState is NavigationEventTransitionState.InProgress
            val bodyModifier = shellBodyModifier(layoutType)
            CompositionLocalProvider(
                LocalInteractivePopActive provides interactivePopActive,
            ) {
                Surface(
                    modifier = bodyModifier,
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Box(Modifier.fillMaxSize()) {
                        RetainedMap(currentTab = currentTab, mapContent = mapContent)
                        LookaheadScope {
                            NavDisplay(
                                sceneState = sceneState,
                                navigationEventState = navigationEventState,
                                sizeTransform = null,
                                transitionSpec = {
                                    shellDestinationEnter(reduceMotion, layoutDirection, motionSpecs)
                                },
                                popTransitionSpec = {
                                    shellDestinationPop(reduceMotion, layoutDirection, motionSpecs)
                                },
                                predictivePopTransitionSpec = { swipeEdge ->
                                    predictivePopTransform(reduceMotion, swipeEdge, layoutDirection, motionSpecs)
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShellNavigationSuiteBar(
    layoutType: NavigationSuiteType,
    currentTab: AppTab,
    unreadCount: Int,
    onSelectTab: (AppTab) -> Unit,
    onBottomBarHeightChange: (Int) -> Unit,
) {
    when (layoutType) {
        NavigationSuiteType.NavigationRail -> {
            Row {
                AppNavigationRail(
                    selectedTab = currentTab,
                    unreadCount = unreadCount,
                    onSelectTab = onSelectTab,
                )
                VerticalDivider()
            }
        }
        NavigationSuiteType.NavigationBar -> {
            DisposableEffect(Unit) {
                onDispose { onBottomBarHeightChange(0) }
            }
            NavigationBar(
                modifier = Modifier.onSizeChanged { size -> onBottomBarHeightChange(size.height) },
            ) {
                AppTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = tab == currentTab,
                        onClick = { onSelectTab(tab) },
                        modifier = Modifier.testTag(tab.testTag),
                        icon = {
                            TabBarIcon(
                                tab = tab,
                                selected = tab == currentTab,
                                unreadCount = unreadCount,
                            )
                        },
                        label = {
                            Text(
                                text = tabLabel(tab),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
        }
        else -> Unit
    }
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
private fun rememberActiveShellEntries(
    isWide: Boolean,
    constrainReadableWidth: Boolean,
    currentTab: AppTab,
    showListDetail: Boolean,
    backStacks: Map<AppTab, List<NavKey>>,
    selectedTool: ToolSelection?,
    showingWatchlist: Boolean,
    showingDiscovery: Boolean,
    slots: AppShellSlots,
): List<NavEntry<NavKey>> {
    val currentTabState = rememberUpdatedState(currentTab)
    val showListDetailState = rememberUpdatedState(showListDetail)
    val isWideState = rememberUpdatedState(isWide)
    val constrainReadableWidthState = rememberUpdatedState(constrainReadableWidth)
    val currentSlots = rememberUpdatedState(slots)
    val visitedTabs = rememberSaveable(
        saver = listSaver<MutableSet<AppTab>, String>(
            save = { it.map(AppTab::name) },
            restore = { saved ->
                saved.mapNotNull { name -> AppTab.entries.find { tab -> tab.name == name } }.toMutableSet()
            },
        ),
    ) {
        mutableSetOf<AppTab>()
    }
    SideEffect {
        visitedTabs.add(currentTab)
    }
    var activeEntries: List<NavEntry<NavKey>> = emptyList()
    for (tab in AppTab.entries) {
        key(tab) {
            if (tab == currentTab || tab in visitedTabs) {
                val tabEntries = rememberTabNavEntries(
                    tab = tab,
                    isWideState = isWideState,
                    constrainReadableWidthState = constrainReadableWidthState,
                    currentTabState = currentTabState,
                    showListDetailState = showListDetailState,
                    backStack = backStacks[tab].orEmpty(),
                    selectedTool = selectedTool,
                    showingWatchlist = showingWatchlist,
                    showingDiscovery = showingDiscovery,
                    slotsState = currentSlots,
                )
                if (tab == currentTab) {
                    activeEntries = tabEntries
                }
            }
        }
    }
    return activeEntries
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
private fun rememberTabNavEntries(
    tab: AppTab,
    isWideState: State<Boolean>,
    constrainReadableWidthState: State<Boolean>,
    currentTabState: State<AppTab>,
    showListDetailState: State<Boolean>,
    backStack: List<NavKey>,
    selectedTool: ToolSelection?,
    showingWatchlist: Boolean,
    showingDiscovery: Boolean,
    slotsState: State<AppShellSlots>,
): List<NavEntry<NavKey>> = key(tab) {
    val isWide = isWideState.value
    val slots = slotsState.value
    val saveableDecorator = rememberSaveableStateHolderNavEntryDecorator<NavKey>()
    val tabShowsListDetail = isWide &&
        tab != AppTab.MAP &&
        !(tab == AppTab.TOOLS && selectedTool?.prefersCollapsedSidebar == true)
    val stack = remember(
        tab,
        backStack,
        slots.toolDetailContent != null,
        slots.settingDetailContent != null,
        tabShowsListDetail,
        showingWatchlist,
        showingDiscovery,
    ) {
        shellTabNavStack(
            tab = tab,
            stack = backStack,
            showToolDetail = slots.toolDetailContent != null || tabShowsListDetail,
            showSettingDetail = slots.settingDetailContent != null || tabShowsListDetail,
            showWatchlistDetail = tabShowsListDetail &&
                tab == AppTab.NODES &&
                showingWatchlist &&
                !showingDiscovery,
        )
    }
    val rootMetadata = remember(tab) {
        ListDetailSceneStrategy.listPane(
            sceneKey = tab,
            detailPlaceholder = { EmptyDetailPane(tab) },
        )
    }
    val viewModelStoreDecorator = rememberViewModelStoreNavEntryDecorator<NavKey>()
    rememberDecoratedNavEntries(
        backStack = stack,
        entryDecorators = listOf(saveableDecorator, viewModelStoreDecorator),
        entryProvider = { navKey ->
            val isDetail = navKey !is NavKey.TabRoot
            val metadata = if (isDetail) {
                ListDetailSceneStrategy.detailPane(sceneKey = tab)
            } else {
                rootMetadata
            }
            NavEntry(
                key = navKey,
                contentKey = navKey.displayContentKey(tab),
                metadata = metadata,
            ) {
                val role = resolveShellContentRole(
                    isDetail = isDetail,
                    isWide = isWideState.value,
                    showListDetail = showListDetailState.value,
                )
                CompositionLocalProvider(LocalShellContentRole provides role) {
                    Box(shellPaneModifier(role)) {
                        ShellDisplayContent(
                            navKey = navKey,
                            isActiveTab = tab == currentTabState.value,
                            constrainReadableWidth = constrainReadableWidthState.value,
                            slots = slotsState.value,
                        )
                    }
                }
            }
        },
    )
}

private fun resolveShellContentRole(isDetail: Boolean, isWide: Boolean, showListDetail: Boolean): ShellContentRole =
    when {
        isDetail && isWide -> ShellContentRole.WideDetail
        isDetail -> ShellContentRole.CompactStacked
        showListDetail -> ShellContentRole.WideList
        else -> ShellContentRole.CompactStacked
    }

@Composable
private fun ShellDisplayContent(
    navKey: NavKey,
    isActiveTab: Boolean,
    constrainReadableWidth: Boolean,
    slots: AppShellSlots,
) {
    when (navKey) {
        is NavKey.TabRoot -> ShellTabRootContent(
            tab = navKey.tab,
            isActiveTab = isActiveTab,
            slots = slots,
        )
        is NavKey.ToolDetail -> {
            val content = slots.toolDetailContent?.let<(@Composable (ToolSelection) -> Unit), @Composable () -> Unit> {
                { it(navKey.tool) }
            } ?: slots.toolsContent
            if (content != null) {
                ProvideTabLifecycle(visible = isActiveTab) {
                    Box(Modifier.fillMaxSize()) { content() }
                }
            } else {
                PlaceholderPane(title = tabLabel(AppTab.TOOLS), modifier = Modifier.fillMaxSize())
            }
        }
        is NavKey.SettingDetail -> {
            val content =
                slots.settingDetailContent?.let<(@Composable (SettingsDestination) -> Unit), @Composable () -> Unit> {
                    { it(navKey.setting) }
                } ?: slots.settingsContent
            if (content != null) {
                ReadableDetailFrame(enabled = constrainReadableWidth) { content() }
            } else {
                PlaceholderPane(title = tabLabel(AppTab.SETTINGS), modifier = Modifier.fillMaxSize())
            }
        }
        NavKey.Watchlist -> {
            val board = slots.watchlistContent ?: LocalWatchlistBoard.current
            if (board != null) {
                ReadableDetailFrame(enabled = constrainReadableWidth) { board() }
            } else {
                EmptyDetailPane(AppTab.NODES)
            }
        }
        is NavKey.ChatDetail -> if (slots.chatDetailContent != null) {
            Box(Modifier.fillMaxSize()) { slots.chatDetailContent.invoke(navKey.route) }
        } else {
            PlaceholderPane(
                title = navKey.route.conversationId,
                subtitle = stringResource(R.string.chats_empty_state_select_conversation),
                modifier = Modifier.fillMaxSize(),
            )
        }
        is NavKey.ContactDetail -> if (slots.contactDetailContent != null) {
            ReadableDetailFrame(enabled = constrainReadableWidth) {
                slots.contactDetailContent.invoke(navKey.contact, navKey.fromDirectChat)
            }
        } else {
            PlaceholderPane(
                title = navKey.contact.routeKey,
                subtitle = stringResource(R.string.contacts_list_select_node),
                modifier = Modifier.fillMaxSize(),
            )
        }
        NavKey.Discovery -> if (slots.discoveryContent != null) {
            ReadableDetailFrame(enabled = constrainReadableWidth) { slots.discoveryContent.invoke() }
        } else {
            EmptyDetailPane(AppTab.NODES)
        }
        NavKey.BlockedContacts -> if (slots.blockedContactsContent != null) {
            ReadableDetailFrame(enabled = constrainReadableWidth) { slots.blockedContactsContent.invoke() }
        } else {
            EmptyDetailPane(AppTab.NODES)
        }
        is NavKey.SavedHistory -> {
            if (slots.savedHistoryContent != null) {
                ReadableDetailFrame(enabled = constrainReadableWidth) {
                    slots.savedHistoryContent.invoke(navKey.contact, navKey.fromDirectChat)
                }
            } else {
                PlaceholderPane(
                    title = navKey.contact.routeKey,
                    subtitle = stringResource(R.string.contacts_list_select_node),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        NavKey.MapFocus -> Unit
    }
}

@Composable
private fun ShellTabRootContent(tab: AppTab, isActiveTab: Boolean, slots: AppShellSlots) {
    val content = when (tab) {
        AppTab.CHATS -> slots.chatsContent
        AppTab.NODES -> slots.nodesContent
        AppTab.TOOLS -> slots.toolsContent
        AppTab.SETTINGS -> slots.settingsContent
        AppTab.MAP -> slots.mapContent
    }
    when {
        tab == AppTab.TOOLS && slots.toolsContent != null -> {
            ProvideTabLifecycle(visible = isActiveTab) {
                Box(Modifier.fillMaxSize()) { slots.toolsContent.invoke() }
            }
        }
        tab == AppTab.MAP && slots.mapContent != null -> Box(Modifier.fillMaxSize())
        content != null -> Box(Modifier.fillMaxSize()) { content() }
        else -> PlaceholderPane(title = tabLabel(tab), modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun ReadableDetailFrame(enabled: Boolean, content: @Composable () -> Unit) {
    if (!enabled) {
        Box(Modifier.fillMaxSize()) { content() }
        return
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.fillMaxSize().widthIn(max = READABLE_DETAIL_MAX_WIDTH_DP.dp)) {
            content()
        }
    }
}

@Composable
private fun EmptyDetailPane(tab: AppTab) {
    PlaceholderPane(
        title = emptyDetailTitle(tab),
        subtitle = emptyDetailSubtitle(tab),
        icon = emptyDetailIcon(tab),
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun TabBarIcon(tab: AppTab, selected: Boolean, unreadCount: Int) {
    val vector = tabIcon(tab, selected)
    if (tab == AppTab.CHATS && unreadCount > 0) {
        val unreadLabel = stringResource(
            R.string.localizable_tabs_chats_unread_accessibility_value,
            unreadCount,
        )
        BadgedBox(badge = {
            Badge {
                Text(
                    badgeText(unreadCount),
                    modifier = Modifier.clearAndSetSemantics { contentDescription = unreadLabel },
                )
            }
        }) {
            Icon(painter = painterResource(vector), contentDescription = null)
        }
    } else {
        Icon(painter = painterResource(vector), contentDescription = null)
    }
}

internal fun shouldShowCompactTabBar(tabBarVisible: Boolean, imeVisible: Boolean): Boolean =
    tabBarVisible && !imeVisible

private fun AnimatedContentTransitionScope<Scene<NavKey>>.shellDestinationEnter(
    reduceMotion: Boolean,
    layoutDirection: LayoutDirection,
    motionSpecs: ShellMotionSpecs,
): ContentTransform {
    val fromTab = displayContentTab(initialState.entries.lastOrNull()?.contentKey)
    val toTab = displayContentTab(targetState.entries.lastOrNull()?.contentKey)
    return if (fromTab != toTab) {
        tabSwitchTransform(reduceMotion, motionSpecs)
    } else {
        hierarchicalTransform(
            forward = true,
            reduceMotion = reduceMotion,
            layoutDirection = layoutDirection,
            motionSpecs = motionSpecs,
        )
    }
}

private fun AnimatedContentTransitionScope<Scene<NavKey>>.shellDestinationPop(
    reduceMotion: Boolean,
    layoutDirection: LayoutDirection,
    motionSpecs: ShellMotionSpecs,
): ContentTransform = hierarchicalTransform(
    forward = false,
    reduceMotion = reduceMotion,
    layoutDirection = layoutDirection,
    motionSpecs = motionSpecs,
)

private fun badgeText(count: Int): String = if (count > BADGE_OVERFLOW_THRESHOLD) "99+" else count.toString()

private data class AppShellAdaptiveConfig(
    val baseDirective: PaneScaffoldDirective,
    val isWide: Boolean,
    val useNavigationRail: Boolean,
    val hasHinge: Boolean,
)

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private fun resolveAppShellAdaptiveConfig(windowAdaptiveInfo: WindowAdaptiveInfo): AppShellAdaptiveConfig {
    val baseDirective = calculatePaneScaffoldDirective(windowAdaptiveInfo)
    val hasSeparatingVerticalHinge = windowAdaptiveInfo.windowPosture.hingeList.any {
        it.isVertical && it.isSeparating
    }
    val isMediumOrLarger = windowAdaptiveInfo.windowSizeClass.isWidthAtLeastBreakpoint(
        WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND,
    )
    val isWide = baseDirective.maxHorizontalPartitions >= 2 ||
        (isMediumOrLarger && hasSeparatingVerticalHinge)
    val hasHinge = baseDirective.excludedBounds.isNotEmpty() ||
        windowAdaptiveInfo.windowPosture.hingeList.isNotEmpty()
    return AppShellAdaptiveConfig(
        baseDirective = baseDirective,
        isWide = isWide,
        useNavigationRail = isWide || isMediumOrLarger,
        hasHinge = hasHinge,
    )
}

private fun shellLayoutType(
    useNavigationRail: Boolean,
    tabBarVisible: Boolean,
    imeVisible: Boolean,
): NavigationSuiteType = when {
    useNavigationRail -> NavigationSuiteType.NavigationRail
    shouldShowCompactTabBar(tabBarVisible, imeVisible) -> NavigationSuiteType.NavigationBar
    else -> NavigationSuiteType.None
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private fun shellPaneDirective(
    baseDirective: PaneScaffoldDirective,
    hasHinge: Boolean,
    showListDetail: Boolean,
): PaneScaffoldDirective = baseDirective.copy(
    maxHorizontalPartitions = if (showListDetail) 2 else 1,
    horizontalPartitionSpacerSize = if (hasHinge) baseDirective.horizontalPartitionSpacerSize else 1.dp,
    defaultPanePreferredWidth = SidebarLayout.CONTENT_COLUMN_TILEABLE_MIN_WIDTH_DP.dp,
)

@Composable
private fun shellPaneModifier(role: ShellContentRole): Modifier = when (role) {
    ShellContentRole.WideList -> Modifier.fillMaxSize().consumeWindowInsets(
        WindowInsets.safeDrawing.only(WindowInsetsSides.End),
    )
    ShellContentRole.WideDetail -> Modifier.fillMaxSize().consumeWindowInsets(
        WindowInsets.safeDrawing.only(WindowInsetsSides.Start),
    )
    ShellContentRole.CompactStacked -> Modifier.fillMaxSize()
}

@Composable
private fun shellBodyModifier(layoutType: NavigationSuiteType): Modifier = when (layoutType) {
    NavigationSuiteType.NavigationBar -> {
        Modifier.fillMaxSize().consumeWindowInsets(NavigationBarDefaults.windowInsets)
    }
    NavigationSuiteType.NavigationRail -> {
        Modifier.fillMaxSize().consumeWindowInsets(
            NavigationRailDefaults.windowInsets.only(WindowInsetsSides.Start),
        )
    }
    else -> Modifier.fillMaxSize()
}

private const val BADGE_OVERFLOW_THRESHOLD = 99
private const val READABLE_DETAIL_MIN_WINDOW_DP = 1100
private const val READABLE_DETAIL_MAX_WIDTH_DP = 960
