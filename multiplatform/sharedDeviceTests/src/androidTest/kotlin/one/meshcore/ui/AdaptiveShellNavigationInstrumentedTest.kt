package one.meshcore.ui

import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.enableSavedStateHandles
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.computeWindowSizeClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import one.meshcore.chat.ui.TimestampFormatting
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.ToolSelection
import one.meshcore.navigation.clearPerRadioSelection
import one.meshcore.navigation.navigateToChannel
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.navigateToDiscovery
import one.meshcore.navigation.navigateToRoom
import one.meshcore.navigation.navigateToSettings
import one.meshcore.navigation.selectSetting
import one.meshcore.navigation.selectTab
import one.meshcore.navigation.selectTool
import one.meshcore.settings.ui.AppSupportFeedbackViewModel
import one.meshcore.settings.ui.DeviceInfoSettingsViewModel
import one.meshcore.settings.ui.SettingsHubDetailScreen
import one.meshcore.settings.ui.SettingsHubListScreen
import one.meshcore.settings.ui.SettingsHubScreenViewModel
import one.meshcore.tools.ui.ToolsHubScreenViewModel
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdaptiveShellNavigationInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val navigation = NavigationCoordinator(scope)
    private lateinit var fixture: AdaptiveShellFixture
    private var room: NodeRemovalFixture? = null

    @After
    fun tearDown() {
        scope.cancel()
        room?.close()
    }

    @Test
    fun primaryShellTabsPassAccessibilityChecks() {
        compose.enableAccessibilityChecks()
        show(useNativeDensity = true)
        for (tab in AppTab.entries) {
            tapTab(tab)
            compose.waitForIdle()
        }
    }

    @Test
    fun directSelectionSurvivesMeasuredWidthChangesAndTabReturn() {
        chatCycle(ChatRoute.Direct(ContactRef.ById(CONTACT))) { navigation.navigateToChat(CONTACT) }
    }

    @Test
    fun channelSelectionSurvivesMeasuredWidthChangesAndTabReturn() {
        chatCycle(ChatRoute.Channel(ChannelRef.ById(CHANNEL))) { navigation.navigateToChannel(CHANNEL) }
    }

    @Test
    fun roomSelectionSurvivesMeasuredWidthChangesAndTabReturn() {
        chatCycle(ChatRoute.Room(ROOM)) { navigation.navigateToRoom(ROOM) }
    }

    @Test
    fun nodeSelectionSurvivesWidthChangesTabReturnAndNativeBack() {
        val contactRef = ContactRef.ById(CONTACT)
        show()
        compose.runOnIdle { navigation.navigateToContactDetail(CONTACT) }
        listOf(AdaptiveShellFixture.MEDIUM_WIDTH, AdaptiveShellFixture.WIDE_WIDTH, AdaptiveShellFixture.COMPACT_WIDTH)
            .forEach { width ->
                resize(width)
                compose.onNodeWithTag(contactRef.routeKey).assertIsDisplayed()
                val list = compose.onNodeWithTag(AdaptiveShellFixture.NODES)
                if (width == AdaptiveShellFixture.WIDE_WIDTH) list.assertIsDisplayed() else list.assertDoesNotExist()
            }
        compose.runOnIdle { navigation.selectTab(AppTab.MAP) }
        resize(AdaptiveShellFixture.WIDE_WIDTH)
        tapTab(AppTab.NODES)
        compose.runOnIdle { assertEquals(contactRef, navigation.selectedContact.value) }
        compose.onNodeWithTag(contactRef.routeKey).assertIsDisplayed()
        pressBack()
        compose.runOnIdle { assertNull(navigation.selectedContact.value) }
        compose.onNodeWithTag(AdaptiveShellFixture.NODES).assertIsDisplayed()
        compose.onNodeWithTag(contactRef.routeKey).assertDoesNotExist()
    }

    @Test
    fun discoverySurvivesWidthsAndTabReturnThenBackRestoresNodes() {
        show()
        compose.runOnIdle { navigation.navigateToDiscovery() }
        listOf(AdaptiveShellFixture.COMPACT_WIDTH, AdaptiveShellFixture.MEDIUM_WIDTH, AdaptiveShellFixture.WIDE_WIDTH)
            .forEach {
                resize(it)
                compose.onNodeWithTag(AdaptiveShellFixture.DISCOVERY).assertIsDisplayed()
            }
        tapTab(AppTab.SETTINGS)
        tapTab(AppTab.NODES)
        compose.onNodeWithTag(AdaptiveShellFixture.DISCOVERY).assertIsDisplayed()
        resize(AdaptiveShellFixture.COMPACT_WIDTH)
        compose.onNode(
            hasText(fixture.tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction(),
        ).assertDoesNotExist()
        pressBack()
        compose.runOnIdle { assertFalse(navigation.nodesShowingDiscovery.value) }
        compose.onNodeWithTag(AdaptiveShellFixture.NODES).assertIsDisplayed()
        compose.onNode(
            hasText(fixture.tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction(),
        ).assertIsDisplayed()
    }

    @Test
    fun collapsingToolOnlyHidesTheActiveToolsList() {
        show()
        resize(AdaptiveShellFixture.WIDE_WIDTH)
        compose.runOnIdle {
            navigation.selectTab(AppTab.TOOLS)
            navigation.selectTool(ToolSelection.TRACE_PATH)
        }
        compose.onNodeWithTag("tools-pane:WideDetail").assertIsDisplayed()
        compose.onNodeWithTag("tools-pane:WideList").assertDoesNotExist()
        tapTab(AppTab.CHATS)
        compose.onNodeWithTag(AdaptiveShellFixture.CHATS).assertIsDisplayed()
        compose.runOnIdle { assertTrue(navigation.isSidebarTiled.value) }
        tapTab(AppTab.NODES)
        compose.onNodeWithTag(AdaptiveShellFixture.NODES).assertIsDisplayed()
        tapTab(AppTab.TOOLS)
        compose.onNodeWithTag("tools-pane:WideList").assertDoesNotExist()
        compose.runOnIdle { assertEquals(ToolSelection.TRACE_PATH, navigation.selectedTool.value) }
        pressBack()
        compose.onNodeWithTag("tools-pane:WideList").assertIsDisplayed()
    }

    @Test
    fun actualRxLogHubRetainsSelectionAcrossWidthsAndTabs() {
        show(liveHubs = true)
        tapTab(AppTab.TOOLS)
        compose.onNodeWithText(fixture.rxLogLabel).performClick()
        compose.runOnIdle { assertEquals(ToolSelection.RX_LOG, navigation.selectedTool.value) }
        resize(AdaptiveShellFixture.MEDIUM_WIDTH)
        resize(AdaptiveShellFixture.WIDE_WIDTH)
        compose.onNodeWithTag("tools-pane:WideList").assertIsDisplayed()
        compose.onNodeWithTag("tools-pane:WideDetail").assertIsDisplayed()
        assertPage(fixture.rxLogLabel, "tools-pane:WideDetail")
        capturePayloadFrame("adaptive-rx-wide.png")
        tapTab(AppTab.NODES)
        tapTab(AppTab.TOOLS)
        compose.runOnIdle { assertEquals(ToolSelection.RX_LOG, navigation.selectedTool.value) }
        assertPage(fixture.rxLogLabel, "tools-pane:WideDetail")
        resize(AdaptiveShellFixture.COMPACT_WIDTH)
        pressBack()
        compose.runOnIdle { assertNull(navigation.selectedTool.value) }
        compose.onNodeWithTag("tools-pane:CompactStacked").assertIsDisplayed()
    }

    @Test
    fun actualSettingsHubRetainsNestedSelectionAndBackVisitsItsParent() {
        show(liveHubs = true)
        compose.runOnIdle { navigation.navigateToSettings(SettingsDestination.App.Diagnostics) }
        resize(AdaptiveShellFixture.MEDIUM_WIDTH)
        resize(AdaptiveShellFixture.WIDE_WIDTH)
        compose.onNodeWithTag("settings-pane:WideList").assertIsDisplayed()
        compose.onNodeWithTag("settings-pane:WideDetail").assertIsDisplayed()
        assertPage(fixture.diagnosticsLabel, "settings-pane:WideDetail")
        tapTab(AppTab.NODES)
        tapTab(AppTab.SETTINGS)
        compose.runOnIdle { assertEquals(SettingsDestination.App.Diagnostics, navigation.selectedSetting.value) }
        assertPage(fixture.diagnosticsLabel, "settings-pane:WideDetail")
        resize(AdaptiveShellFixture.COMPACT_WIDTH)
        pressBack()
        compose.runOnIdle { assertEquals(SettingsDestination.App.Feedback, navigation.selectedSetting.value) }
        assertPage(fixture.feedbackLabel, "settings-pane:CompactStacked")
        pressBack()
        compose.runOnIdle { assertNull(navigation.selectedSetting.value) }
        compose.onNodeWithTag("settings-pane:CompactStacked").assertIsDisplayed()
    }

    @Test
    fun radioResetCannotRestoreInactiveSelectionsAfterResizing() {
        val contactRef = ContactRef.ById(CONTACT)
        val directConvId = ChatRoute.Direct(contactRef).conversationId
        show()
        compose.runOnIdle {
            navigation.navigateToChat(CONTACT)
            navigation.navigateToContactDetail(CONTACT)
            navigation.selectTool(ToolSelection.RX_LOG)
            navigation.navigateToSettings(SettingsDestination.Device.DeviceInfo)
            navigation.selectTab(AppTab.MAP)
            navigation.clearPerRadioSelection()
        }
        resize(AdaptiveShellFixture.WIDE_WIDTH)
        tapTab(AppTab.CHATS)
        compose.onNodeWithTag(AdaptiveShellFixture.CHATS).assertIsDisplayed()
        compose.onNodeWithTag(directConvId).assertDoesNotExist()
        tapTab(AppTab.NODES)
        compose.onNodeWithTag(AdaptiveShellFixture.NODES).assertIsDisplayed()
        compose.onNodeWithTag(contactRef.routeKey).assertDoesNotExist()
        tapTab(AppTab.TOOLS)
        compose.runOnIdle { assertNull(navigation.selectedTool.value) }
        tapTab(AppTab.SETTINGS)
        compose.runOnIdle { assertNull(navigation.selectedSetting.value) }
        resize(AdaptiveShellFixture.COMPACT_WIDTH)
        compose.runOnIdle {
            assertNull(navigation.selectedContact.value)
            assertNull(navigation.chatsSelectedRoute.value)
        }
    }

    private fun assertPage(label: String, parent: String) {
        val pages = compose.onAllNodes(hasText(label) and hasAnyAncestor(hasTestTag(parent)))
        val count = pages.fetchSemanticsNodes().size
        assertTrue("Missing rendered page $label in $parent", count > 0)
        assertTrue((0 until count).any { runCatching { pages[it].assertIsDisplayed() }.isSuccess })
    }

    private fun chatCycle(route: ChatRoute, open: () -> Unit) {
        show()
        compose.runOnIdle(open)
        listOf(AdaptiveShellFixture.COMPACT_WIDTH, AdaptiveShellFixture.MEDIUM_WIDTH, AdaptiveShellFixture.WIDE_WIDTH)
            .forEach { width ->
                resize(width)
                compose.onNodeWithTag(route.conversationId).assertIsDisplayed()
                val list = compose.onNodeWithTag(AdaptiveShellFixture.CHATS)
                if (width == AdaptiveShellFixture.WIDE_WIDTH) list.assertIsDisplayed() else list.assertIsNotDisplayed()
            }
        tapTab(AppTab.NODES)
        tapTab(AppTab.CHATS)
        compose.runOnIdle { assertEquals(route, navigation.chatsSelectedRoute.value) }
        compose.onNodeWithTag(route.conversationId).assertIsDisplayed()
        resize(AdaptiveShellFixture.COMPACT_WIDTH)
        pressBack()
        compose.runOnIdle { assertNull(navigation.chatsSelectedRoute.value) }
        compose.onNodeWithTag(AdaptiveShellFixture.CHATS).assertIsDisplayed()
    }

    private fun show(liveHubs: Boolean = false, useNativeDensity: Boolean = false) {
        val currentRoom = if (liveHubs) {
            NodeRemovalFixture(InstrumentationRegistry.getInstrumentation().targetContext).also { this.room = it }
        } else {
            null
        }
        compose.runOnUiThread {
            compose.activity.enableEdgeToEdge()
            compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            navigation.selectTab(AppTab.NODES)
        }
        fixture = AdaptiveShellFixture(
            navigation = navigation,
            physicalWidth = compose.activity.resources.displayMetrics.widthPixels,
            useNativeDensity = useNativeDensity,
            toolsFactory = currentRoom?.let { active ->
                {
                    ToolsHubScreenViewModel(
                        selectedTool = navigation.selectedTool,
                        onSelectTool = navigation::selectTool,
                        contactService = active.contactService,
                        radioId = active.currentRadioId,
                        connectionState = active.connectionState,
                    )
                }
            },
            settingsFactory = currentRoom?.let { _ ->
                { SettingsHubScreenViewModel() }
            },
        )
        compose.setContent { fixture.Content() }
        if (useNativeDensity) {
            compose.waitForIdle()
        } else {
            resize(AdaptiveShellFixture.COMPACT_WIDTH)
        }
    }

    private fun resize(width: Float) {
        compose.runOnIdle { fixture.widthDp = width }
        compose.waitUntil(TIMEOUT_MS) { navigation.isSidebarWide.value == (width == AdaptiveShellFixture.WIDE_WIDTH) }
        compose.waitForIdle()
        val root = compose.onNodeWithTag(AdaptiveShellFixture.ROOT).fetchSemanticsNode().boundsInRoot
        val density = compose.activity.resources.displayMetrics.widthPixels / AdaptiveShellFixture.WIDE_WIDTH
        assertEquals(width, root.width / density, DP_TOLERANCE)
        if (navigation.tabBarVisible.value || width != AdaptiveShellFixture.COMPACT_WIDTH) {
            val setting = compose.onNode(
                hasText(fixture.tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction(),
            ).fetchSemanticsNode().boundsInRoot
            if (width == AdaptiveShellFixture.COMPACT_WIDTH) {
                assertTrue(setting.center.y > root.height * BOTTOM_FRACTION)
            } else {
                assertTrue(setting.center.x < root.width * RAIL_FRACTION)
            }
        }
    }

    private fun tapTab(tab: AppTab) {
        compose.onNode(hasText(fixture.tabLabels.getValue(tab)) and hasClickAction()).performClick()
        compose.waitForIdle()
    }

    private fun pressBack() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }

    private companion object {
        val CONTACT = Uuid.normalized("10000000-0000-0000-0000-000000000001")
        val CHANNEL = Uuid.normalized("20000000-0000-0000-0000-000000000001")
        const val ROOM = "30000000-0000-0000-0000-000000000001"
        const val TIMEOUT_MS = 5_000L
        const val DP_TOLERANCE = 1f
        const val BOTTOM_FRACTION = 0.8f
        const val RAIL_FRACTION = 0.2f
    }
}

internal class AdaptiveShellFixture(
    val navigation: NavigationCoordinator,
    private val physicalWidth: Int,
    private val useNativeDensity: Boolean = false,
    toolsFactory: (() -> ToolsHubScreenViewModel)? = null,
    settingsFactory: (() -> SettingsHubScreenViewModel)? = null,
) {
    var toolsFactory by mutableStateOf(toolsFactory)
    var settingsFactory by mutableStateOf(settingsFactory)
    var widthDp by mutableStateOf(COMPACT_WIDTH)
    val tabLabels = mutableMapOf<AppTab, String>()
    var rxLogLabel = ""
        private set
    var diagnosticsLabel = ""
        private set
    var feedbackLabel = ""
        private set

    @Composable
    fun Content() {
        TimestampFormatting {
            val tools by navigation.selectedTool.collectAsState()
            val settings by navigation.selectedSetting.collectAsState()
            AppTab.entries.forEach { tabLabels[it] = tabLabel(it) }
            rxLogLabel = stringResource(R.string.tools_rx_log)
            diagnosticsLabel = stringResource(R.string.settings_diagnostics_header)
            feedbackLabel = stringResource(R.string.settings_feedback_title)
            val native = LocalDensity.current
            val effectiveDensity = if (useNativeDensity) {
                native
            } else {
                Density(physicalWidth / WIDE_WIDTH, native.fontScale)
            }
            val shellModifier = if (useNativeDensity) {
                Modifier.fillMaxSize().testTag(ROOT)
            } else {
                Modifier.width(widthDp.dp).fillMaxHeight().testTag(ROOT)
            }
            val effectiveWidthDp = if (useNativeDensity) physicalWidth / native.density else widthDp
            CompositionLocalProvider(LocalDensity provides effectiveDensity) {
                val activeToolsFactory = toolsFactory
                val activeSettingsFactory = settingsFactory
                val toolsStoreOwner = activeToolsFactory?.let {
                    remember(it) { SavedStateScopedOwner() }.also { owner ->
                        DisposableEffect(owner) { onDispose { owner.clear() } }
                    }
                }
                val settingsStoreOwner = activeSettingsFactory?.let {
                    remember(it) { SavedStateScopedOwner() }.also { owner ->
                        DisposableEffect(owner) { onDispose { owner.clear() } }
                    }
                }
                TestMetroHost(
                    viewModelProviders = mapOf(
                        AppSupportFeedbackViewModel::class to { AppSupportFeedbackViewModel() },
                        DeviceInfoSettingsViewModel::class to { DeviceInfoSettingsViewModel() },
                        SettingsHubScreenViewModel::class to {
                            activeSettingsFactory?.invoke() ?: SettingsHubScreenViewModel()
                        },
                        ToolsHubScreenViewModel::class to {
                            activeToolsFactory?.invoke() ?: ToolsHubScreenViewModel(
                                selectedTool = navigation.selectedTool,
                                onSelectTool = navigation::selectTool,
                            )
                        },
                    ),
                ) {
                    AppShell(
                        coordinator = navigation,
                        modifier = shellModifier,
                        windowAdaptiveInfo = WindowAdaptiveInfo(
                            windowSizeClass = WindowSizeClass.BREAKPOINTS_V2.computeWindowSizeClass(
                                widthDp = effectiveWidthDp,
                                heightDp = FIXTURE_HEIGHT_DP,
                            ),
                            windowPosture = Posture(),
                        ),
                        nodesContent = { Marker(NODES) },
                        discoveryContent = { Marker(DISCOVERY) },
                        chatsContent = { Marker(CHATS) },
                        chatDetailContent = { Marker(it.conversationId) },
                        contactDetailContent = { contact, _ -> Marker(contact.routeKey) },
                        toolsContent = {
                            RolePane(TOOLS) {
                                if (toolsStoreOwner == null) {
                                    Text(tools?.name ?: TOOLS)
                                } else {
                                    CompositionLocalProvider(LocalViewModelStoreOwner provides toolsStoreOwner) {
                                        ShellToolsTab()
                                    }
                                }
                            }
                        },
                        toolDetailContent = { tool ->
                            RolePane(TOOLS) {
                                val owner = toolsStoreOwner
                                if (owner == null) {
                                    Text(tool.name)
                                } else {
                                    CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                                        ShellToolsDetailTab(tool = tool)
                                    }
                                }
                            }
                        },
                        settingsContent = {
                            RolePane(SETTINGS) {
                                if (settingsStoreOwner == null) {
                                    Text(settings?.storageKey ?: SETTINGS)
                                } else {
                                    CompositionLocalProvider(LocalViewModelStoreOwner provides settingsStoreOwner) {
                                        SettingsHubListScreen(
                                            selected = settings,
                                            onSelect = navigation::selectSetting,
                                        )
                                    }
                                }
                            }
                        },
                        settingDetailContent = { setting ->
                            RolePane(SETTINGS) {
                                val owner = settingsStoreOwner
                                if (owner == null) {
                                    Text(setting.storageKey)
                                } else {
                                    CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                                        SettingsHubDetailScreen(
                                            selected = setting,
                                            onSelect = navigation::selectSetting,
                                        )
                                    }
                                }
                            }
                        },
                        mapContent = { Marker(MAP) },
                    )
                }
            }
        }
    }

    private class SavedStateScopedOwner :
        ViewModelStoreOwner,
        SavedStateRegistryOwner,
        LifecycleOwner,
        HasDefaultViewModelProviderFactory {
        override val viewModelStore = ViewModelStore()
        private val lifecycleRegistry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)

        override val lifecycle: Lifecycle get() = lifecycleRegistry
        override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
        override val defaultViewModelProviderFactory: ViewModelProvider.Factory
            get() = ViewModelProvider.NewInstanceFactory()
        override val defaultViewModelCreationExtras: CreationExtras
            get() = MutableCreationExtras().apply {
                set(SAVED_STATE_REGISTRY_OWNER_KEY, this@SavedStateScopedOwner)
                set(VIEW_MODEL_STORE_OWNER_KEY, this@SavedStateScopedOwner)
            }

        init {
            savedStateController.performAttach()
            enableSavedStateHandles()
            savedStateController.performRestore(null)
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        }

        fun clear() {
            lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
            viewModelStore.clear()
        }
    }

    @Composable
    private fun Marker(tag: String) {
        Box(Modifier.fillMaxSize().testTag(tag)) { Text(tag) }
    }

    @Composable
    private fun RolePane(tag: String, content: @Composable () -> Unit) {
        val role = LocalShellContentRole.current
        Box(Modifier.fillMaxSize().testTag("$tag:$role")) { content() }
    }

    companion object {
        const val COMPACT_WIDTH = 480f
        const val MEDIUM_WIDTH = 700f
        const val WIDE_WIDTH = 1_000f
        private const val FIXTURE_HEIGHT_DP = 900f
        const val ROOT = "adaptive-shell"
        const val NODES = "nodes-list"
        const val DISCOVERY = "nodes-discovery"
        const val CHATS = "chats-list"
        const val TOOLS = "tools-pane"
        const val SETTINGS = "settings-pane"
        const val MAP = "map-pane"
    }
}
