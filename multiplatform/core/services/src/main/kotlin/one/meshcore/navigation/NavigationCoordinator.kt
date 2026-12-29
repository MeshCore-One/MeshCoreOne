package one.meshcore.navigation

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import one.meshcore.chat.ChatScrollRequest
import one.meshcore.layout.SidebarLayout
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore

data class MapFocusRequest(val latitude: Double, val longitude: Double)

@SingleIn(AppScope::class)
class NavigationCoordinator(private val scope: CoroutineScope, internal val preferences: PreferencesStore? = null) {
    @Inject
    constructor(
        @one.meshcore.di.AppCoroutineScope scope: CoroutineScope,
        preferences: Lazy<PreferencesStore>,
    ) : this(scope, preferences.value)
    private val selectedTabState = MutableStateFlow(AppTab.CHATS)
    internal val activeRadioIdState = MutableStateFlow<String?>(null)
    internal var pendingSavedNavigation: PersistedNavigationState? = null
    private val navigationRestoreReadyState = MutableStateFlow(false)
    internal var navigationRestoreReady: Boolean
        get() = navigationRestoreReadyState.value
        set(value) {
            navigationRestoreReadyState.value = value
        }

    val selectedTab: StateFlow<AppTab> = selectedTabState.asStateFlow()

    private val sidebarWideState = MutableStateFlow(false)

    val isSidebarWide: StateFlow<Boolean> = sidebarWideState.asStateFlow()

    private val backStackState = MutableStateFlow<Map<AppTab, List<NavKey>>>(emptyMap())

    val backStacks: StateFlow<Map<AppTab, List<NavKey>>> = backStackState.asStateFlow()

    private val _tabBarVisible = MutableStateFlow(computeTabBarVisible(AppTab.CHATS, emptyMap()))
    val tabBarVisible: StateFlow<Boolean> = _tabBarVisible.asStateFlow()

    internal var cliInitialKeyboardFocusClaimed = false

    private val _selectedTool = MutableStateFlow<ToolSelection?>(null)
    val selectedTool: StateFlow<ToolSelection?> = _selectedTool.asStateFlow()

    private val _selectedSetting = MutableStateFlow<SettingsDestination?>(null)
    val selectedSetting: StateFlow<SettingsDestination?> = _selectedSetting.asStateFlow()

    private val _isSidebarTiled = MutableStateFlow(
        computeSidebarTiled(wide = false, tab = AppTab.CHATS, tool = null),
    )
    val isSidebarTiled: StateFlow<Boolean> = _isSidebarTiled.asStateFlow()

    private val _chatsSelectedRoute = MutableStateFlow<ChatRoute?>(null)
    val chatsSelectedRoute: StateFlow<ChatRoute?> = _chatsSelectedRoute.asStateFlow()

    private val _selectedContact = MutableStateFlow<ContactRef?>(null)
    val selectedContact: StateFlow<ContactRef?> = _selectedContact.asStateFlow()

    private val _nodesShowingDiscovery = MutableStateFlow(false)
    val nodesShowingDiscovery: StateFlow<Boolean> = _nodesShowingDiscovery.asStateFlow()

    private val _nodesShowingBlocked = MutableStateFlow(false)
    val nodesShowingBlocked: StateFlow<Boolean> = _nodesShowingBlocked.asStateFlow()

    private val _nodesShowingWatchlist = MutableStateFlow(false)
    val nodesShowingWatchlist: StateFlow<Boolean> = _nodesShowingWatchlist.asStateFlow()

    var mapReturnTabIndex: Int? = null

    internal val pendingScrollState = MutableStateFlow<ChatScrollRequest?>(null)

    val pendingScrollTarget: StateFlow<ChatScrollRequest?> = pendingScrollState.asStateFlow()

    internal val pendingMapFocusState = MutableStateFlow<MapFocusRequest?>(null)

    val pendingMapFocus: StateFlow<MapFocusRequest?> = pendingMapFocusState.asStateFlow()

    internal val droppedMapPinState = MutableStateFlow<MapFocusRequest?>(null)

    val droppedMapPin: StateFlow<MapFocusRequest?> = droppedMapPinState.asStateFlow()

    internal val radioSheetEpochState = MutableStateFlow(0)

    val radioSheetEpoch: StateFlow<Int> = radioSheetEpochState.asStateFlow()

    internal val modalStackState = MutableStateFlow<List<ShellModalRoute>>(emptyList())

    val modalStack: StateFlow<List<ShellModalRoute>> = modalStackState.asStateFlow()

    init {
        if (preferences != null) {
            scope.launch {
                try {
                    preferences.getInt(SELECTED_TAB_KEY)?.let { restored ->
                        val tab = AppTab.entries.firstOrNull { it.index == restored }
                        if (!hasNavigatedBeforeTabRestore() && tab != null) {
                            setSelectedTab(tab)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
                launch {
                    selectedTabState.collect { tab ->
                        try {
                            preferences.putInt(SELECTED_TAB_KEY, tab.index)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    fun navigationStateJsonFlow(): Flow<String> = combine(
        selectedTabState,
        backStackState,
        activeRadioIdState,
        modalStackState,
        navigationRestoreReadyState,
    ) { tab, _, radio, _, restoreReady ->
        if (!restoreReady) {
            null
        } else {
            encodePersistedNavigationState(snapshotForPersistence(radio).copy(selectedTab = tab.index))
        }
    }.filterNotNull().distinctUntilChanged()

    fun seedSavedNavigationJson(raw: String, isConnected: Boolean = false) {
        val decoded = decodePersistedNavigationState(raw) ?: return
        if (navigationRestoreReady) {
            if (!hasNavigatedBeforeNavigationRestore()) {
                applyRestoredNavigationState(decoded, activeRadioIdState.value, isConnected)
            }
        } else {
            pendingSavedNavigation = decoded
        }
    }

    val isOnValidTabForDeviceMenuTip: Boolean
        get() = selectedTabState.value.showsConnectionIndicator

    internal fun hasNavigatedBeforeNavigationRestore(): Boolean = modalStackState.value.isNotEmpty() ||
        backStackState.value.values.any { it.isNotEmpty() }

    // A cold-start deep link, notification tap, or SavedStateHandle seed can restore navigation
    // before DataStore reads SELECTED_TAB_KEY; do not overwrite the active destination.
    private fun hasNavigatedBeforeTabRestore(): Boolean = pendingSavedNavigation != null ||
        selectedTabState.value != AppTab.CHATS ||
        modalStackState.value.isNotEmpty() ||
        backStackState.value.values.any { it.isNotEmpty() }

    internal fun setSelectedTab(tab: AppTab) {
        selectedTabState.value = tab
        refreshDerivedStates()
    }

    internal fun setSidebarWideValue(wide: Boolean) {
        sidebarWideState.value = wide
        refreshDerivedStates()
    }

    internal fun setBackStacks(stacks: Map<AppTab, List<NavKey>>) {
        backStackState.value = stacks
        refreshDerivedStates()
    }

    internal inline fun updateBackStacks(transform: (Map<AppTab, List<NavKey>>) -> Map<AppTab, List<NavKey>>) {
        backStackState.value = transform(backStackState.value)
        refreshDerivedStates()
    }

    internal fun applyNavigationMutation(tab: AppTab, stacks: Map<AppTab, List<NavKey>>) {
        selectedTabState.value = tab
        backStackState.value = stacks
        refreshDerivedStates()
    }

    private fun refreshDerivedStates() {
        val tab = selectedTabState.value
        val stacks = backStackState.value
        val wide = sidebarWideState.value
        val tool = stacks.toolSelection()
        _tabBarVisible.value = computeTabBarVisible(tab, stacks)
        _selectedTool.value = tool
        _selectedSetting.value = stacks.settingSelection()
        _isSidebarTiled.value = computeSidebarTiled(wide, tab, tool)
        _chatsSelectedRoute.value =
            (stacks[AppTab.CHATS]?.lastOrNull { it is NavKey.ChatDetail } as? NavKey.ChatDetail)?.route
        _selectedContact.value = when (val top = stacks[AppTab.NODES]?.lastOrNull()) {
            is NavKey.ContactDetail -> top.contact
            is NavKey.SavedHistory -> top.contact
            else -> null
        }
        val nodesStack = stacks[AppTab.NODES].orEmpty()
        _nodesShowingDiscovery.value = nodesStack.any { it is NavKey.Discovery }
        _nodesShowingBlocked.value = nodesStack.any { it is NavKey.BlockedContacts }
        _nodesShowingWatchlist.value = nodesStack.any { it is NavKey.Watchlist }
    }

    companion object {
        const val SELECTED_TAB_KEY = "nav.selectedTab"

        const val NAVIGATION_STATE_KEY = "nav.state.v1"

        const val MAX_CHAT_BACK_STACK_DEPTH: Int = 8
    }
}

private fun Map<AppTab, List<NavKey>>.toolSelection(): ToolSelection? =
    (this[AppTab.TOOLS]?.lastOrNull() as? NavKey.ToolDetail)?.tool

private fun Map<AppTab, List<NavKey>>.settingSelection(): SettingsDestination? =
    (this[AppTab.SETTINGS]?.lastOrNull() as? NavKey.SettingDetail)?.setting

private fun computeTabBarVisible(tab: AppTab, stacks: Map<AppTab, List<NavKey>>): Boolean =
    !(stacks[tab]?.lastOrNull()?.hidesNavigationBar ?: false)

private fun computeSidebarTiled(wide: Boolean, tab: AppTab, tool: ToolSelection?): Boolean {
    val toolCollapses = tab == AppTab.TOOLS && tool?.prefersCollapsedSidebar == true
    return SidebarLayout.isSidebarTiled(isWide = wide, toolCollapsesSidebar = toolCollapses)
}

fun NavigationCoordinator.backStackOf(tab: AppTab): List<NavKey> = backStacks.value[tab] ?: emptyList()

fun NavigationCoordinator.canPop(tab: AppTab): Boolean = backStackOf(tab).isNotEmpty()

internal fun NavigationCoordinator.dropChatsContactInfoIfPresent() {
    val stack = backStackOf(AppTab.CHATS)
    val top = stack.lastOrNull() as? NavKey.ContactDetail ?: return
    if (!top.fromDirectChat) return
    val trimmed = stack.dropLast(1)
    updateBackStacks { stacks ->
        if (trimmed.isEmpty()) stacks - AppTab.CHATS else stacks + (AppTab.CHATS to trimmed)
    }
}

fun NavigationCoordinator.push(tab: AppTab, key: NavKey) {
    updateBackStacks { it + (tab to (backStackOf(tab) + key)) }
}

fun NavigationCoordinator.pop(tab: AppTab): Boolean {
    val stack = backStackOf(tab)
    if (stack.isEmpty()) return false
    val newStack = stack.dropLast(1)
    updateBackStacks { stacks ->
        if (newStack.isEmpty()) stacks - tab else stacks + (tab to newStack)
    }
    if (newStack.isEmpty()) {
        clearHoistedSelectionFor(tab)
    }
    return true
}

fun NavigationCoordinator.popToRoot(tab: AppTab) {
    if (backStackOf(tab).isEmpty()) return
    updateBackStacks { it - tab }
    clearHoistedSelectionFor(tab)
}

private fun NavigationCoordinator.clearHoistedSelectionFor(tab: AppTab) {
    when (tab) {
        AppTab.CHATS, AppTab.NODES, AppTab.SETTINGS -> Unit
        AppTab.TOOLS -> cliInitialKeyboardFocusClaimed = false
        AppTab.MAP -> restoreTabAfterMapFocus()
    }
}

private fun NavigationCoordinator.restoreTabAfterMapFocus() {
    pendingMapFocusState.value = null
    val returnIndex = mapReturnTabIndex
    mapReturnTabIndex = null
    if (returnIndex == null) return
    setSelectedTab(AppTab.fromIndex(returnIndex))
}

internal fun NavigationCoordinator.replaceTop(tab: AppTab, key: NavKey) {
    updateBackStacks { it + (tab to listOf(key)) }
}

fun NavigationCoordinator.reconcileSelectedChatRoute(
    retainingDirectContactIDs: Set<Uuid>?,
    refresh: (ChatRoute) -> ChatRoute?,
) {
    val current = chatsSelectedRoute.value ?: return
    val refreshed = refresh(current)
    when {
        refreshed == null -> {
            val directId = (current as? ChatRoute.Direct)?.contact?.idOrNull
            val retained = retainingDirectContactIDs == null ||
                (directId != null && directId in retainingDirectContactIDs)
            if (current !is ChatRoute.Direct || !retained) closeChatsSelection()
        }
        current.roomConnection() == true && refreshed.roomConnection() == false ->
            presentDisconnectedRoom((refreshed as ChatRoute.Room).sessionId)
        else -> {
            updateBackStacks { stacks ->
                stacks.mapValues { (tab, stack) ->
                    if (tab != AppTab.CHATS) {
                        stack
                    } else {
                        stack.map { key ->
                            if (key is NavKey.ChatDetail && key.route.conversationId == current.conversationId) {
                                key.copy(route = refreshed)
                            } else {
                                key
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun NavigationCoordinator.presentDisconnectedRoom(sessionId: String) {
    closeChatsSelection()
    pushReplacingKind(ShellOverlayRoute.RoomAuth(sessionId))
}

private fun NavigationCoordinator.closeChatsSelection() {
    updateBackStacks { it - AppTab.CHATS }
}

private fun ChatRoute.roomConnection(): Boolean? = (this as? ChatRoute.Room)?.isConnected

private val navigationStateJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
}

// Stores entity IDs only so ephemeral payloads and channel secrets never reach SavedStateHandle.
@Serializable
internal sealed interface PersistedModalRoute {
    @Serializable
    @SerialName("overlay")
    data class Overlay(val route: ShellOverlayRoute) : PersistedModalRoute

    @Serializable
    @SerialName("share-my-contact")
    data object ShareMyContact : PersistedModalRoute

    @Serializable
    @SerialName("connect-radio")
    data object ConnectRadio : PersistedModalRoute

    @Serializable
    @SerialName("join-hashtag")
    data class JoinHashtagFromMessage(val rawChannelName: String) : PersistedModalRoute
}

@Serializable
internal data class PersistedNavigationState(
    val radioId: String? = null,
    val selectedTab: Int = AppTab.CHATS.index,
    val chats: List<NavKey> = emptyList(),
    val nodes: List<NavKey> = emptyList(),
    val selectedTool: ToolSelection? = null,
    val selectedSetting: SettingsDestination? = null,
    val modals: List<PersistedModalRoute> = emptyList(),
)

internal fun encodePersistedNavigationState(state: PersistedNavigationState): String =
    navigationStateJson.encodeToString(PersistedNavigationState.serializer(), state)

internal fun decodePersistedNavigationState(raw: String): PersistedNavigationState? = try {
    navigationStateJson.decodeFromString(PersistedNavigationState.serializer(), raw)
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

internal fun NavKey.toPersistedNavKeyOrNull(): NavKey? = when (this) {
    is NavKey.ChatDetail -> when (val chatRoute = route) {
        is ChatRoute.Channel -> if (chatRoute.channel.isPersistable) {
            NavKey.ChatDetail(chatRoute.navigationIdentity())
        } else {
            null
        }
        is ChatRoute.Direct, is ChatRoute.Room -> NavKey.ChatDetail(chatRoute.navigationIdentity())
    }
    is NavKey.ContactDetail,
    NavKey.Discovery,
    NavKey.BlockedContacts,
    NavKey.Watchlist,
    -> this
    is NavKey.TabRoot,
    is NavKey.ToolDetail,
    is NavKey.SettingDetail,
    is NavKey.SavedHistory,
    NavKey.MapFocus,
    -> null
}

internal fun NavKey.toRestorableNavKeyOrNull(isConnected: Boolean = false): NavKey? = when (this) {
    is NavKey.ChatDetail -> when (val chatRoute = route) {
        is ChatRoute.Room -> if (isConnected) null else NavKey.ChatDetail(chatRoute.copy(isConnected = false))
        is ChatRoute.Direct, is ChatRoute.Channel -> this
    }
    is NavKey.ContactDetail,
    NavKey.Discovery,
    NavKey.BlockedContacts,
    NavKey.Watchlist,
    -> this
    is NavKey.TabRoot,
    is NavKey.ToolDetail,
    is NavKey.SettingDetail,
    is NavKey.SavedHistory,
    NavKey.MapFocus,
    -> null
}

internal fun ShellModalRoute.toPersistedModalRouteOrNull(): PersistedModalRoute? {
    if (!isPersisted) return null
    return when (this) {
        is ShellOverlayRoute -> PersistedModalRoute.Overlay(this)
        ShellSheetRoute.ShareMyContact -> PersistedModalRoute.ShareMyContact
        ShellSheetRoute.ConnectRadio -> PersistedModalRoute.ConnectRadio
        is ShellSheetRoute.JoinHashtagFromMessage -> PersistedModalRoute.JoinHashtagFromMessage(rawChannelName)
        is ShellSheetRoute.ShareContact,
        is ShellSheetRoute.ConfirmAddContact,
        is ShellSheetRoute.JoinChannelLink,
        is ShellSheetRoute.MentionPicker,
        is ShellSheetRoute.ShareTextPicker,
        is ShellDialogRoute,
        -> null
    }
}

internal fun PersistedModalRoute.toModalRoute(): ShellModalRoute = when (this) {
    is PersistedModalRoute.Overlay -> route
    PersistedModalRoute.ShareMyContact -> ShellSheetRoute.ShareMyContact
    PersistedModalRoute.ConnectRadio -> ShellSheetRoute.ConnectRadio
    is PersistedModalRoute.JoinHashtagFromMessage -> ShellSheetRoute.JoinHashtagFromMessage(rawChannelName)
}

internal fun NavigationCoordinator.snapshotForPersistence(radioId: String?): PersistedNavigationState =
    PersistedNavigationState(
        radioId = radioId,
        selectedTab = selectedTab.value.index,
        chats = backStackOf(AppTab.CHATS).mapNotNull { it.toPersistedNavKeyOrNull() },
        nodes = backStackOf(AppTab.NODES).mapNotNull { it.toPersistedNavKeyOrNull() },
        selectedTool = selectedTool.value,
        selectedSetting = selectedSetting.value,
        modals = modalStackState.value.mapNotNull { it.toPersistedModalRouteOrNull() },
    )

suspend fun NavigationCoordinator.restoreNavigationState(activeRadioId: Uuid?, isConnected: Boolean) {
    val activeRadio = activeRadioId?.value
    val saved = pendingSavedNavigation
    pendingSavedNavigation = null
    activeRadioIdState.value = activeRadio
    navigationRestoreReady = true
    if (saved == null || hasNavigatedBeforeNavigationRestore()) return
    applyRestoredNavigationState(saved, activeRadio, isConnected)
}

internal fun NavigationCoordinator.applyRestoredNavigationState(
    saved: PersistedNavigationState,
    activeRadio: String?,
    isConnected: Boolean,
) {
    val sameRadio = saved.radioId != null && saved.radioId == activeRadio
    val restoredTab = AppTab.entries.firstOrNull { it.index == saved.selectedTab } ?: AppTab.CHATS

    val restoredChats = if (sameRadio) {
        saved.chats.mapNotNull { it.toRestorableNavKeyOrNull(isConnected = isConnected) }
    } else {
        emptyList()
    }
    val topRoomSessionId = if (sameRadio && isConnected) {
        ((saved.chats.lastOrNull() as? NavKey.ChatDetail)?.route as? ChatRoute.Room)?.sessionId
    } else {
        null
    }
    val restoredNodes = if (sameRadio) {
        saved.nodes.mapNotNull { it.toRestorableNavKeyOrNull() }
    } else {
        emptyList()
    }

    val keptTool = saved.selectedTool?.takeIf { !it.requiresRadio || (isConnected && sameRadio) }

    val savedSetting = saved.selectedSetting
    val keepSetting = savedSetting != null &&
        savedSetting != SettingsDestination.Device.ConfigImport &&
        (!savedSetting.requiresDevice || (isConnected && sameRadio))
    val keptSetting = savedSetting.takeIf { keepSetting }

    val updatedStacks = buildMap {
        if (restoredChats.isNotEmpty()) put(AppTab.CHATS, restoredChats)
        if (restoredNodes.isNotEmpty()) put(AppTab.NODES, restoredNodes)
        if (keptTool != null) put(AppTab.TOOLS, listOf(NavKey.ToolDetail(keptTool)))
        if (keptSetting != null) {
            put(
                AppTab.SETTINGS,
                keptSetting.navigationChain(isDeviceConnected = isConnected).map { NavKey.SettingDetail(it) },
            )
        }
    }
    applyNavigationMutation(tab = restoredTab, stacks = updatedStacks)

    val restoredModals = saved.modals.map { it.toModalRoute() }.filter {
        !it.dismissOnRadioTeardown || (isConnected && sameRadio)
    }
    modalStackState.value = if (topRoomSessionId != null && restoredTab == AppTab.CHATS) {
        restoredModals.filterNot { it is ShellOverlayRoute.RoomAuth } + ShellOverlayRoute.RoomAuth(topRoomSessionId)
    } else {
        restoredModals
    }
}

fun NavigationCoordinator.setActiveRadioId(radioId: Uuid?) {
    val next = radioId?.value
    val previous = activeRadioIdState.value
    activeRadioIdState.value = next
    if (previous != null && next != previous) {
        clearPerRadioSelection()
    } else if (next == null && previous != null) {
        updateBackStacks { it - AppTab.CHATS - AppTab.NODES }
        clearPerDeviceSelection()
        modalStackState.update { stack -> stack.filterNot { it.dismissOnRadioTeardown } }
        radioSheetEpochState.value += 1
    }
}

fun NavigationCoordinator.selectTab(tab: AppTab) {
    if (tab != AppTab.MAP) {
        mapReturnTabIndex = null
    }
    setSelectedTab(tab)
}

fun NavigationCoordinator.setSidebarWide(wide: Boolean) {
    setSidebarWideValue(wide)
}

fun NavigationCoordinator.selectTool(tool: ToolSelection?) {
    if (selectedTool.value != tool) cliInitialKeyboardFocusClaimed = false
    updateBackStacks { stacks ->
        if (tool == null) {
            stacks - AppTab.TOOLS
        } else {
            stacks + (AppTab.TOOLS to listOf(NavKey.ToolDetail(tool)))
        }
    }
}

fun NavigationCoordinator.claimCliInitialKeyboardFocus(): Boolean {
    if (selectedTool.value != ToolSelection.CLI || cliInitialKeyboardFocusClaimed) return false
    cliInitialKeyboardFocusClaimed = true
    return true
}

fun NavigationCoordinator.selectSetting(setting: SettingsDestination?, isDeviceConnected: Boolean = true) {
    updateBackStacks { stacks ->
        if (setting == null) {
            stacks - AppTab.SETTINGS
        } else {
            val chain = setting.navigationChain(isDeviceConnected = isDeviceConnected).map { NavKey.SettingDetail(it) }
            stacks + (AppTab.SETTINGS to chain)
        }
    }
}

fun NavigationCoordinator.navigateToSettings(setting: SettingsDestination, isDeviceConnected: Boolean = true) {
    selectSetting(setting, isDeviceConnected)
    setSelectedTab(AppTab.SETTINGS)
}

fun NavigationCoordinator.canHandleSystemBack(): Boolean = canPop(selectedTab.value)

fun NavigationCoordinator.handleSystemBack(isDeviceConnected: Boolean = true): Boolean {
    val tab = selectedTab.value
    return when {
        tab == AppTab.TOOLS && selectedTool.value != null -> pop(AppTab.TOOLS)
        tab == AppTab.SETTINGS && backStackOf(AppTab.SETTINGS).isNotEmpty() -> {
            val remaining = backStackOf(AppTab.SETTINGS).dropLast(1).let { popped ->
                if (isDeviceConnected) {
                    popped
                } else {
                    popped.dropLastWhile { (it as? NavKey.SettingDetail)?.setting?.requiresDevice == true }
                }
            }
            updateBackStacks { stacks ->
                if (remaining.isEmpty()) stacks - AppTab.SETTINGS else stacks + (AppTab.SETTINGS to remaining)
            }
            true
        }
        else -> pop(tab)
    }
}

fun NavigationCoordinator.clearDroppedMapPin() {
    droppedMapPinState.value = null
}

fun NavigationCoordinator.clearPendingLinks() {
    modalStackState.update { stack -> stack.filterNot { it.isStagedDeepLinkOrShortcut() } }
    clearPerRadioSelection()
}

private fun ShellModalRoute.isStagedDeepLinkOrShortcut(): Boolean = when (this) {
    is ShellSheetRoute.ConfirmAddContact,
    is ShellSheetRoute.JoinChannelLink,
    is ShellSheetRoute.JoinHashtagFromMessage,
    is ShellSheetRoute.ShareTextPicker,
    is ShellDialogRoute.SendMessageConfirm,
    is ShellDialogRoute.SendAdvertConfirm,
    -> true
    else -> false
}

fun NavigationCoordinator.clearPerRadioSelection() {
    replaceConversationIntents()
    mapReturnTabIndex = null
    popToRoot(AppTab.CHATS)
    popToRoot(AppTab.NODES)
    popToRoot(AppTab.MAP)
    modalStackState.update { stack -> stack.filterNot { it.dismissOnRadioTeardown } }
    radioSheetEpochState.value += 1
    clearPerDeviceSelection()
}

fun NavigationCoordinator.clearPerDeviceSelection() {
    if (selectedTool.value?.requiresRadio == true) {
        selectTool(null)
    }
    updateBackStacks { stacks ->
        val settingsStack = stacks[AppTab.SETTINGS] ?: return@updateBackStacks stacks
        val filtered = settingsStack.filterNot {
            (it as? NavKey.SettingDetail)?.setting?.requiresDevice == true
        }
        if (filtered.isEmpty()) {
            stacks - AppTab.SETTINGS
        } else {
            stacks + (AppTab.SETTINGS to filtered)
        }
    }
}

fun NavigationCoordinator.clearDeviceSettingsIfImportEnded(identityRebuildUnpublished: Boolean) {
    if (identityRebuildUnpublished) return
    clearPerDeviceSelection()
    if (selectedSetting.value == SettingsDestination.Device.ConfigImport) {
        selectSetting(null)
    }
}
