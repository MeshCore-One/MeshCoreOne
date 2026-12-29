package one.meshcore.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.computeWindowSizeClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellDialogRoute
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.ToolSelection
import one.meshcore.navigation.handleSystemBack
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.navigateToContactDetailFromChat
import one.meshcore.navigation.navigateToMap
import one.meshcore.navigation.popModal
import one.meshcore.navigation.presentOverlay
import one.meshcore.navigation.pushModal
import one.meshcore.navigation.selectTab
import one.meshcore.navigation.selectTool
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class, ExperimentalMaterial3AdaptiveApi::class)
class AppShellAdaptiveLayoutTest {
    @Test
    fun compactHidesBottomBarWhenChatDetailIsOpenAndRestoresOnBack() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        val tabLabels = mutableMapOf<AppTab, String>()
        runComposeUiTest {
            setContent {
                AppTab.entries.forEach { tabLabels[it] = tabLabel(it) }
                ShellTestHost(onInput = { backInput = it }) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = adaptiveInfo(COMPACT_WIDTH.value),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(CHATS_LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag("detail-${route.conversationId}"))
                        },
                    )
                }
            }
            waitForIdle()
            val settingsNavNode = onNode(hasText(tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction())
            settingsNavNode.assertIsDisplayed()
            assertTrue(settingsNavNode.getUnclippedBoundsInRoot().top > 600.dp)

            coordinator.navigateToChat(ALICE_ID)
            waitForIdle()
            onNodeWithTag("detail-${ChatRoute.Direct(ContactRef.ById(ALICE_ID)).conversationId}").assertIsDisplayed()
            settingsNavNode.assertDoesNotExist()

            backInput.backCompleted()
            waitForIdle()
            assertNull(coordinator.chatsSelectedRoute.value)
            onNodeWithTag(CHATS_LIST_TAG).assertIsDisplayed()
            onNode(hasText(tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction()).assertIsDisplayed()
        }
    }

    @Test
    fun mediumUsesNavigationRailAndSinglePaneChatDetail() {
        val coordinator = NavigationCoordinator(hostScope())
        val tabLabels = mutableMapOf<AppTab, String>()
        runComposeUiTest {
            setContent {
                AppTab.entries.forEach { tabLabels[it] = tabLabel(it) }
                ShellTestHost {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(MEDIUM_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = adaptiveInfo(MEDIUM_WIDTH.value),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(CHATS_LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag("detail-${route.conversationId}"))
                        },
                    )
                }
            }
            waitForIdle()
            val settingsNavNode = onNode(hasText(tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction())
            settingsNavNode.assertIsDisplayed()
            assertTrue(settingsNavNode.getUnclippedBoundsInRoot().right < 120.dp)

            coordinator.navigateToChat(BOB_ID)
            waitForIdle()
            onNodeWithTag("detail-${ChatRoute.Direct(ContactRef.ById(BOB_ID)).conversationId}").assertIsDisplayed()
            onNodeWithTag(CHATS_LIST_TAG).assertDoesNotExist()
            settingsNavNode.assertIsDisplayed()
        }
    }

    @Test
    fun expandedTilesTwoPanesAndCollapsesFullBleedForMapAndCollapsingTools() {
        val coordinator = NavigationCoordinator(hostScope())
        runComposeUiTest {
            setContent {
                ShellTestHost {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(EXPANDED_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = adaptiveInfo(EXPANDED_WIDTH.value),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(CHATS_LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag("detail-${route.conversationId}"))
                        },
                        toolsContent = { Box(Modifier.fillMaxSize().testTag(TOOLS_LIST_TAG)) },
                        toolDetailContent = { tool ->
                            Box(Modifier.fillMaxSize().testTag("tool-${tool.name}"))
                        },
                        mapContent = { Box(Modifier.fillMaxSize().testTag(MAP_TAG)) },
                    )
                }
            }
            waitForIdle()
            coordinator.navigateToChat(CHARLIE_ID)
            waitForIdle()
            onNodeWithTag(CHATS_LIST_TAG).assertIsDisplayed()
            onNodeWithTag("detail-${ChatRoute.Direct(ContactRef.ById(CHARLIE_ID)).conversationId}").assertIsDisplayed()

            coordinator.selectTab(AppTab.TOOLS)
            coordinator.selectTool(ToolSelection.RX_LOG)
            waitForIdle()
            onNodeWithTag(TOOLS_LIST_TAG).assertIsDisplayed()
            onNodeWithTag("tool-RX_LOG").assertIsDisplayed()

            coordinator.selectTool(ToolSelection.LINE_OF_SIGHT)
            waitForIdle()
            onNodeWithTag(TOOLS_LIST_TAG).assertDoesNotExist()
            onNodeWithTag("tool-LINE_OF_SIGHT").assertIsDisplayed()

            coordinator.selectTool(ToolSelection.TRACE_PATH)
            waitForIdle()
            onNodeWithTag(TOOLS_LIST_TAG).assertDoesNotExist()
            onNodeWithTag("tool-TRACE_PATH").assertIsDisplayed()

            coordinator.selectTab(AppTab.MAP)
            waitForIdle()
            onNodeWithTag(MAP_TAG).assertIsDisplayed()
        }
    }

    @Test
    fun foldableSeparatingVerticalHingeExcludesHingeBoundsFromDualPaneDirective() {
        val hingeRect = Rect(left = 440f, top = 0f, right = 460f, bottom = 900f)
        val adaptiveInfo = WindowAdaptiveInfo(
            windowSizeClass = WindowSizeClass.BREAKPOINTS_V2.computeWindowSizeClass(widthDp = 900f, heightDp = 900f),
            windowPosture = Posture(
                isTabletop = false,
                hingeList = listOf(
                    HingeInfo(
                        bounds = hingeRect,
                        isFlat = false,
                        isVertical = true,
                        isSeparating = true,
                        isOccluding = true,
                    ),
                ),
            ),
        )
        val directive = calculatePaneScaffoldDirective(adaptiveInfo)
        assertTrue(directive.maxHorizontalPartitions >= 2)
        assertEquals(listOf(hingeRect), directive.excludedBounds)

        val coordinator = NavigationCoordinator(hostScope())
        val sub840Foldable = WindowAdaptiveInfo(
            windowSizeClass = WindowSizeClass.BREAKPOINTS_V2.computeWindowSizeClass(
                widthDp = MEDIUM_WIDTH.value,
                heightDp = 900f,
            ),
            windowPosture = Posture(
                isTabletop = false,
                hingeList = listOf(
                    HingeInfo(
                        bounds = Rect(left = 340f, top = 0f, right = 360f, bottom = 900f),
                        isFlat = false,
                        isVertical = true,
                        isSeparating = true,
                        isOccluding = true,
                    ),
                ),
            ),
        )
        runComposeUiTest {
            setContent {
                ShellTestHost {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(MEDIUM_WIDTH, 900.dp),
                        windowAdaptiveInfo = sub840Foldable,
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(CHATS_LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag("detail-${route.conversationId}"))
                        },
                        mapContent = { Box(Modifier.fillMaxSize().testTag(MAP_TAG)) },
                    )
                }
            }
            waitForIdle()
            coordinator.navigateToChat(HINGE_PEER_ID)
            waitForIdle()
            assertTrue(coordinator.isSidebarWide.value)
            onNodeWithTag(CHATS_LIST_TAG).assertIsDisplayed()
            val detailTag = "detail-${ChatRoute.Direct(ContactRef.ById(HINGE_PEER_ID)).conversationId}"
            onNodeWithTag(detailTag).assertIsDisplayed()

            coordinator.selectTab(AppTab.MAP)
            waitForIdle()
            onNodeWithTag(MAP_TAG).assertIsDisplayed()
        }
    }

    @Test
    fun overlayHostPopsScanContactBackToAddContactAndPreservesOpenChat() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        runComposeUiTest {
            setContent {
                ShellTestHost(onInput = { backInput = it }) {
                    val modalStack by coordinator.modalStack.collectAsState()
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = adaptiveInfo(COMPACT_WIDTH.value),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(CHATS_LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag("detail-${route.conversationId}"))
                        },
                    )
                    ShellModalLayerHost(
                        coordinator = coordinator,
                        modalStack = modalStack,
                    ) { route, popOne, dismissAll ->
                        if (route is ShellOverlayRoute) {
                            ShellOverlayContent(
                                route = route,
                                coordinator = coordinator,
                                popOne = popOne,
                                dismissAll = dismissAll,
                                onLinkTap = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            val aliceConvId = ChatRoute.Direct(ContactRef.ById(ALICE_ID)).conversationId
            coordinator.navigateToChat(ALICE_ID)
            coordinator.presentOverlay(ShellOverlayRoute.ScanContact)
            waitForIdle()
            assertEquals(
                listOf(ShellOverlayRoute.AddContact, ShellOverlayRoute.ScanContact),
                coordinator.modalStack.value,
            )

            backInput.backCompleted()
            waitForIdle()
            assertEquals(listOf(ShellOverlayRoute.AddContact), coordinator.modalStack.value)
            assertEquals(aliceConvId, coordinator.chatsSelectedRoute.value?.conversationId)

            backInput.backCompleted()
            waitForIdle()
            assertTrue(coordinator.modalStack.value.isEmpty())
            assertEquals(aliceConvId, coordinator.chatsSelectedRoute.value?.conversationId)

            backInput.backCompleted()
            waitForIdle()
            assertNull(coordinator.chatsSelectedRoute.value)
        }
    }

    @Test
    fun modalLayerHostRendersSheetAndDialogViaNavigation3Scenes() {
        val coordinator = NavigationCoordinator(hostScope())
        runComposeUiTest {
            setContent {
                ShellTestHost {
                    val modalStack by coordinator.modalStack.collectAsState()
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = adaptiveInfo(COMPACT_WIDTH.value),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(CHATS_LIST_TAG)) },
                    )
                    ShellModalLayerHost(
                        coordinator = coordinator,
                        modalStack = modalStack,
                    ) { route, popOne, _ ->
                        when (route) {
                            is ShellSheetRoute -> Text("sheet-body", modifier = Modifier.testTag("modal-sheet-body"))
                            is ShellDialogRoute -> AlertDialogCard(
                                title = "dialog-title",
                                message = "dialog-message",
                                confirmLabel = "OK",
                                onConfirm = popOne,
                            )
                            is ShellOverlayRoute -> Unit
                        }
                    }
                }
            }
            waitForIdle()

            coordinator.pushModal(ShellSheetRoute.ShareMyContact)
            waitForIdle()
            onNodeWithTag("modal-sheet-body").assertIsDisplayed()
            assertTrue(coordinator.popModal())
            waitForIdle()
            onNodeWithTag("modal-sheet-body").assertDoesNotExist()

            coordinator.pushModal(
                ShellDialogRoute.SendAdvertResult(one.meshcore.navigation.SendAdvertShortcutOutcome.Failed),
            )
            waitForIdle()
            onNodeWithTag(CHATS_LIST_TAG).assertExists()
            assertTrue(coordinator.popModal())
            waitForIdle()
            assertTrue(coordinator.modalStack.value.isEmpty())
        }
    }

    @Test
    fun hidesNavigationBarCoversDirectAndNodesContactDetailAndRestoresOnPop() {
        val coordinator = NavigationCoordinator(hostScope())
        assertTrue(coordinator.tabBarVisible.value)

        coordinator.navigateToChat(ALICE_ID)
        assertFalse(coordinator.tabBarVisible.value)

        coordinator.navigateToContactDetailFromChat(ALICE_ID)
        assertFalse(coordinator.tabBarVisible.value)

        coordinator.navigateToContactDetail(BOB_ID)
        assertEquals(AppTab.NODES, coordinator.selectedTab.value)
        assertFalse(coordinator.tabBarVisible.value)

        assertTrue(coordinator.handleSystemBack())
        assertTrue(coordinator.tabBarVisible.value)
    }

    @Test
    fun mapTabKeepsNavDisplayMountedAllowsMapInteractionAndPopsMapFocusToOrigin() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        var mapClicks = 0
        runComposeUiTest {
            setContent {
                ShellTestHost(onInput = { backInput = it }) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = adaptiveInfo(COMPACT_WIDTH.value),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(CHATS_LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag("detail-${route.conversationId}"))
                        },
                        mapContent = {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .testTag(MAP_TAG)
                                    .clickable { mapClicks += 1 },
                            )
                        },
                    )
                }
            }
            waitForIdle()
            val aliceTag = "detail-${ChatRoute.Direct(ContactRef.ById(ALICE_ID)).conversationId}"
            coordinator.navigateToChat(ALICE_ID)
            waitForIdle()
            onNodeWithTag(aliceTag).assertIsDisplayed()

            coordinator.navigateToMap(12.5, -40.25)
            waitForIdle()
            assertEquals(AppTab.MAP, coordinator.selectedTab.value)
            onNodeWithTag(MAP_TAG).assertIsDisplayed()
            onNodeWithTag(MAP_TAG).performClick()
            assertEquals(1, mapClicks)

            backInput.backCompleted()
            waitForIdle()
            assertEquals(AppTab.CHATS, coordinator.selectedTab.value)
            onNodeWithTag(aliceTag).assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w392dp-h851dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactPushedToolsHideBottomBarAndRestoreOnBack() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        val tabLabels = mutableMapOf<AppTab, String>()
        runComposeUiTest {
            setContent {
                AppTab.entries.forEach { tabLabels[it] = tabLabel(it) }
                ShellTestHost(onInput = { backInput = it }) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(392.dp, 851.dp),
                        windowAdaptiveInfo = adaptiveInfo(392f, 851f),
                        toolsContent = { Box(Modifier.fillMaxSize().testTag(TOOLS_LIST_TAG)) },
                        toolDetailContent = { tool ->
                            Box(Modifier.fillMaxSize().testTag("tool-${tool.name}"))
                        },
                    )
                }
            }
            waitForIdle()
            coordinator.selectTab(AppTab.TOOLS)
            waitForIdle()
            val settingsNavNode = onNode(hasText(tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction())
            settingsNavNode.assertIsDisplayed()

            coordinator.selectTool(ToolSelection.RX_LOG)
            waitForIdle()
            settingsNavNode.assertDoesNotExist()
            onNodeWithTag("tool-RX_LOG").assertIsDisplayed()

            coordinator.selectTool(ToolSelection.LINE_OF_SIGHT)
            waitForIdle()
            onNodeWithTag("tool-LINE_OF_SIGHT").assertIsDisplayed()
            settingsNavNode.assertDoesNotExist()
            val screenshot = onRoot().captureToImage()
            assertTrue(screenshot.width > 0 && screenshot.height > 0)

            coordinator.selectTool(ToolSelection.LIVE_MAP)
            waitForIdle()
            onNodeWithTag("tool-LIVE_MAP").assertIsDisplayed()
            settingsNavNode.assertDoesNotExist()

            backInput.backCompleted()
            waitForIdle()
            onNodeWithTag(TOOLS_LIST_TAG).assertIsDisplayed()
            onNode(hasText(tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction()).assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w840dp-h900dp-xxhdpi")
    fun wideLayoutKeepsNavigationRailVisibleForSheetTools() {
        val coordinator = NavigationCoordinator(hostScope())
        val tabLabels = mutableMapOf<AppTab, String>()
        runComposeUiTest {
            setContent {
                AppTab.entries.forEach { tabLabels[it] = tabLabel(it) }
                ShellTestHost {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(WIDE_BREAKPOINT_WIDTH, 900.dp),
                        windowAdaptiveInfo = adaptiveInfo(WIDE_BREAKPOINT_WIDTH.value, 900f),
                        toolsContent = { Box(Modifier.fillMaxSize().testTag(TOOLS_LIST_TAG)) },
                        toolDetailContent = { tool ->
                            Box(Modifier.fillMaxSize().testTag("tool-${tool.name}"))
                        },
                    )
                }
            }
            waitForIdle()
            coordinator.selectTab(AppTab.TOOLS)
            coordinator.selectTool(ToolSelection.LINE_OF_SIGHT)
            waitForIdle()

            val settingsNavNode = onNode(hasText(tabLabels.getValue(AppTab.SETTINGS)) and hasClickAction())
            onNodeWithTag("tool-LINE_OF_SIGHT").assertIsDisplayed()
            settingsNavNode.assertIsDisplayed()
            assertTrue(settingsNavNode.getUnclippedBoundsInRoot().right < 120.dp)

            coordinator.selectTool(ToolSelection.LIVE_MAP)
            waitForIdle()
            onNodeWithTag("tool-LIVE_MAP").assertIsDisplayed()
            settingsNavNode.assertIsDisplayed()
        }
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test
    fun wideToCompactRotationWithMaterialListItemsDoesNotCrashInLookahead() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        var wide by mutableStateOf(true)
        runComposeUiTest {
            setContent {
                val width = if (wide) EXPANDED_WIDTH else COMPACT_WIDTH
                ShellTestHost(onInput = { backInput = it }) {
                    MaterialTheme {
                        AppShell(
                            coordinator = coordinator,
                            modifier = Modifier.size(width, WINDOW_HEIGHT),
                            windowAdaptiveInfo = adaptiveInfo(width.value),
                            chatsContent = {
                                Column(Modifier.fillMaxSize().testTag(CHATS_LIST_TAG)) {
                                    ListItem(
                                        supportingContent = { Text("List supporting") },
                                    ) { Text("List item") }
                                    SegmentedListItem(
                                        onClick = {},
                                        shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                                    ) { Text("Segmented list item") }
                                }
                            },
                            chatDetailContent = { route ->
                                Column(Modifier.fillMaxSize().testTag("detail-${route.conversationId}")) {
                                    ListItem(
                                        supportingContent = { Text("Detail supporting") },
                                    ) { Text("Detail item") }
                                    SegmentedListItem(
                                        onClick = {},
                                        shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                                    ) { Text("Segmented detail item") }
                                }
                            },
                        )
                    }
                }
            }
            waitForIdle()
            coordinator.navigateToChat(ALICE_ID)
            waitForIdle()
            assertTrue(coordinator.isSidebarWide.value)
            onNodeWithText("Segmented list item").assertIsDisplayed()
            onNodeWithText("Segmented detail item").assertIsDisplayed()

            wide = false
            waitForIdle()
            assertFalse(coordinator.isSidebarWide.value)
            onNodeWithText("Detail item").assertIsDisplayed()
            onNodeWithText("Segmented detail item").assertIsDisplayed()
            onNodeWithTag(CHATS_LIST_TAG).assertDoesNotExist()

            backInput.backCompleted()
            waitForIdle()
            onNodeWithText("List item").assertIsDisplayed()
            onNodeWithText("Segmented list item").assertIsDisplayed()

            wide = true
            waitForIdle()
            assertTrue(coordinator.isSidebarWide.value)
            onNodeWithText("Segmented list item").assertIsDisplayed()

            wide = false
            waitForIdle()
            assertFalse(coordinator.isSidebarWide.value)
            onNodeWithText("Segmented list item").assertIsDisplayed()
        }
    }

    @Composable
    private fun ShellTestHost(onInput: (DirectNavigationEventInput) -> Unit = {}, content: @Composable () -> Unit) {
        val lifecycleOwner = remember { TestLifecycleOwner() }
        val navigationOwner = rememberNavigationEventDispatcherOwner()
        val input = remember { DirectNavigationEventInput().also(onInput) }
        DisposableEffect(navigationOwner) {
            navigationOwner.navigationEventDispatcher.addInput(input)
            onDispose { navigationOwner.navigationEventDispatcher.removeInput(input) }
        }
        CompositionLocalProvider(
            LocalLifecycleOwner provides lifecycleOwner,
            LocalNavigationEventDispatcherOwner provides navigationOwner,
        ) {
            TestMetroHost(
                viewModelProviders = emptyMap(),
                content = content,
            )
        }
    }

    private fun hostScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun adaptiveInfo(widthDp: Float, heightDp: Float = WINDOW_HEIGHT.value): WindowAdaptiveInfo =
        WindowAdaptiveInfo(
            windowSizeClass = WindowSizeClass.BREAKPOINTS_V2.computeWindowSizeClass(
                widthDp = widthDp,
                heightDp = heightDp,
            ),
            windowPosture = Posture(),
        )

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle = registry

        init {
            registry.currentState = Lifecycle.State.RESUMED
        }
    }

    private companion object {
        val ALICE_ID = Uuid.normalized("B0000000-0000-0000-0000-0000000000A1")
        val BOB_ID = Uuid.normalized("B0000000-0000-0000-0000-0000000000B2")
        val CHARLIE_ID = Uuid.normalized("B0000000-0000-0000-0000-0000000000C3")
        val HINGE_PEER_ID = Uuid.normalized("B0000000-0000-0000-0000-0000000000D4")
        val COMPACT_WIDTH = 400.dp
        val MEDIUM_WIDTH = 700.dp
        val WIDE_BREAKPOINT_WIDTH = 840.dp
        val EXPANDED_WIDTH = 900.dp
        val WINDOW_HEIGHT = 800.dp
        const val CHATS_LIST_TAG = "chats-list"
        const val TOOLS_LIST_TAG = "tools-list"
        const val MAP_TAG = "map-root"
    }
}
