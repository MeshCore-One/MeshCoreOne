package one.meshcore.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.computeWindowSizeClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ChatErrorMessages
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.chat.ui.reload
import one.meshcore.contact.ContactService
import one.meshcore.contact.NodeSegment
import one.meshcore.contact.ui.ContactListScreenViewModel
import one.meshcore.layout.SidebarLayout
import one.meshcore.map.ui.LocalMapLibreHostRenderer
import one.meshcore.map.ui.MapHostConfig
import one.meshcore.map.ui.MapLibreHostRenderer
import one.meshcore.map.ui.MapScreen
import one.meshcore.map.ui.MapScreenViewModel
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.NotificationConversationOpen
import one.meshcore.navigation.PendingConversationOpen
import one.meshcore.navigation.ShellModalRoute
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.ToolSelection
import one.meshcore.navigation.clearPerRadioSelection
import one.meshcore.navigation.handleSystemBack
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.navigateToContacts
import one.meshcore.navigation.navigateToDiscovery
import one.meshcore.navigation.openDirectNotification
import one.meshcore.navigation.popModal
import one.meshcore.navigation.pushModal
import one.meshcore.navigation.selectTab
import one.meshcore.navigation.selectTool
import one.meshcore.notification.ConversationKey
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.tools.ui.RxLogScreen
import one.meshcore.uitesting.TestLifecycleOwner
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class CompactDestinationHostTest {
    @Test
    fun chatBackReturnsToThePreviousChat() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator, onInput = { backInput = it }) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(PHONE_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(PHONE_WIDTH),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag(detailTag(route.conversationId)))
                        },
                    )
                }
            }
            waitForIdle()
            val convA = ChatRoute.Direct(ContactRef.ById(CONTACT_A_ID)).conversationId
            val convB = ChatRoute.Direct(ContactRef.ById(CONTACT_B_ID)).conversationId
            coordinator.navigateToChat(CONTACT_A_ID)
            coordinator.navigateToChat(CONTACT_B_ID)
            waitForIdle()
            onNodeWithTag(detailTag(convB)).assertIsDisplayed()
            onNodeWithTag(LIST_TAG).assertDoesNotExist()

            backInput.backCompleted()
            waitForIdle()
            onNodeWithTag(detailTag(convA)).assertIsDisplayed()
            onNodeWithTag(detailTag(convB)).assertDoesNotExist()

            backInput.backCompleted()
            waitForIdle()
            onNodeWithTag(LIST_TAG).assertIsDisplayed()
            onNodeWithTag(detailTag(convA)).assertDoesNotExist()
            assertNull(coordinator.selectedContact.value)
        }
    }

    @Test
    fun predictiveDragKeepsTheOpenChatUntilTheGestureEnds() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator, onInput = { backInput = it }) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(PHONE_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(PHONE_WIDTH),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag(detailTag(route.conversationId)))
                        },
                    )
                }
            }
            waitForIdle()
            val convA = ChatRoute.Direct(ContactRef.ById(CONTACT_A_ID)).conversationId
            val convB = ChatRoute.Direct(ContactRef.ById(CONTACT_B_ID)).conversationId
            coordinator.navigateToChat(CONTACT_A_ID)
            coordinator.navigateToChat(CONTACT_B_ID)
            waitForIdle()
            onNodeWithTag(detailTag(convB)).assertIsDisplayed()
            onNodeWithTag(detailTag(convA)).assertDoesNotExist()

            backInput.backStarted(predictiveDrag(progress = 0f))
            waitForIdle()
            assertEquals(convB, coordinator.chatsSelectedRoute.value?.conversationId)

            backInput.backProgressed(predictiveDrag(progress = DRAG_PROGRESS))
            waitForIdle()
            assertEquals(convB, coordinator.chatsSelectedRoute.value?.conversationId)
            onNodeWithTag(LIST_TAG).assertDoesNotExist()

            backInput.backCancelled()
            waitForIdle()
            assertEquals(convB, coordinator.chatsSelectedRoute.value?.conversationId)
            onNodeWithTag(detailTag(convB)).assertIsDisplayed()
            onNodeWithTag(detailTag(convA)).assertDoesNotExist()

            backInput.backStarted(predictiveDrag(progress = 0f))
            backInput.backProgressed(predictiveDrag(progress = DRAG_PROGRESS))
            backInput.backCompleted()
            waitForIdle()
            assertEquals(convA, coordinator.chatsSelectedRoute.value?.conversationId)
            onNodeWithTag(detailTag(convA)).assertIsDisplayed()
            onNodeWithTag(detailTag(convB)).assertDoesNotExist()
        }
    }

    @Test
    fun predictiveDragOfTheLastChatShowsTheList() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator, onInput = { backInput = it }) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(PHONE_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(PHONE_WIDTH),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag(detailTag(route.conversationId)))
                        },
                    )
                }
            }
            waitForIdle()
            val convA = ChatRoute.Direct(ContactRef.ById(CONTACT_A_ID)).conversationId
            coordinator.navigateToChat(CONTACT_A_ID)
            waitForIdle()
            onNodeWithTag(detailTag(convA)).assertIsDisplayed()
            onNodeWithTag(LIST_TAG).assertDoesNotExist()

            backInput.backStarted(predictiveDrag(progress = 0f))
            backInput.backProgressed(predictiveDrag(progress = DRAG_PROGRESS))
            waitForIdle()
            assertEquals(convA, coordinator.chatsSelectedRoute.value?.conversationId)
            onNodeWithTag(LIST_TAG).assertIsDisplayed()

            backInput.backCancelled()
            waitForIdle()
            assertEquals(convA, coordinator.chatsSelectedRoute.value?.conversationId)
            onNodeWithTag(detailTag(convA)).assertIsDisplayed()
            onNodeWithTag(LIST_TAG).assertDoesNotExist()

            backInput.backStarted(predictiveDrag(progress = 0f))
            backInput.backProgressed(predictiveDrag(progress = DRAG_PROGRESS))
            backInput.backCompleted()
            waitForIdle()
            assertNull(coordinator.chatsSelectedRoute.value)
            onNodeWithTag(LIST_TAG).assertIsDisplayed()
            onNodeWithTag(detailTag(convA)).assertDoesNotExist()
        }
    }

    @Test
    fun selectedContactStaysInMemoryAndDiscoveryStaysOnTheCoordinator() {
        val preferences = InMemoryPreferencesStore()
        val coordinator = NavigationCoordinator(hostScope(), preferences)
        lateinit var backInput: DirectNavigationEventInput
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator, onInput = { backInput = it }) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(COMPACT_WIDTH),
                        nodesContent = { Box(Modifier.fillMaxSize().testTag(NODES_TAG)) },
                        contactDetailContent = { contact, _ ->
                            Box(Modifier.fillMaxSize().testTag(contactTag(contact.routeKey)))
                        },
                        discoveryContent = { Box(Modifier.fillMaxSize().testTag(DISCOVERY_TAG)) },
                    )
                }
            }
            waitForIdle()
            coordinator.navigateToContactDetail(CONTACT_ID)
            waitForIdle()
            onNodeWithTag(contactTag(ContactRef.ById(CONTACT_ID).routeKey)).assertIsDisplayed()
            assertEquals(ContactRef.ById(CONTACT_ID), coordinator.selectedContact.value)
            val stored = runBlocking { preferences.snapshot() }
            assertFalse(stored.values.any { it == CONTACT_ID.value })

            backInput.backCompleted()
            waitForIdle()
            onNodeWithTag(NODES_TAG).assertIsDisplayed()
            assertNull(coordinator.selectedContact.value)

            coordinator.navigateToDiscovery()
            waitForIdle()
            onNodeWithTag(DISCOVERY_TAG).assertIsDisplayed()
            assertTrue(coordinator.nodesShowingDiscovery.value)
            backInput.backCompleted()
            waitForIdle()
            onNodeWithTag(NODES_TAG).assertIsDisplayed()
            assertFalse(coordinator.nodesShowingDiscovery.value)
            assertFalse(coordinator.handleSystemBack())
        }
    }

    @Test
    fun selectedNodesSegmentSurvivesOpeningAContactAndBack() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        val radio = TEST_RADIO_ID
        val favorite = testContactDto(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { FAVORITE_KEY_BYTE.toByte() },
            name = "Fav",
            isFavorite = true,
        )
        withSeededContactService(favorite) { service ->
            val probe = NodesSegmentProbe()
            runComposeUiTest {
                setContent {
                    ProductionBackHost(coordinator, onInput = { backInput = it }) {
                        AppShell(
                            coordinator = coordinator,
                            modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                            windowAdaptiveInfo = testAdaptiveInfo(COMPACT_WIDTH),
                            nodesContent = { NodesSegmentSlot(service = service, radio = radio, probe = probe) },
                            contactDetailContent = { contact, _ ->
                                Box(Modifier.fillMaxSize().testTag(contactTag(contact.routeKey)))
                            },
                        )
                    }
                }
                waitForIdle()
                coordinator.selectTab(AppTab.NODES)
                waitForIdle()
                onNodeWithTag(SEGMENT_TAG).assertTextEquals(NodeSegment.FAVORITES.raw)
                assertEquals(1, probe.compositions)
                assertTrue(checkNotNull(probe.viewModel).listState.value.hasLoadedOnce)

                for (segment in RETAINED_SEGMENTS) {
                    checkNotNull(probe.viewModel).setSegment(segment)
                    waitForIdle()
                    onNodeWithTag(SEGMENT_TAG).assertTextEquals(segment.raw)

                    coordinator.navigateToContactDetail(CONTACT_ID)
                    waitForIdle()
                    onNodeWithTag(contactTag(ContactRef.ById(CONTACT_ID).routeKey)).assertIsDisplayed()
                    onNodeWithTag(SEGMENT_TAG).assertDoesNotExist()
                    assertEquals(0, probe.compositions)

                    backInput.backCompleted()
                    waitForIdle()
                    assertEquals(1, probe.compositions)
                    assertEquals(segment, checkNotNull(probe.viewModel).listState.value.segment)
                    runBlocking { checkNotNull(probe.viewModel).load() }
                    assertEquals(segment, checkNotNull(probe.viewModel).listState.value.segment)
                    onNodeWithTag(SEGMENT_TAG).assertIsDisplayed()
                    onNodeWithTag(SEGMENT_TAG).assertTextEquals(segment.raw)
                    assertNull(coordinator.selectedContact.value)
                }
            }
        }
    }

    @Test
    fun selectedNodesSegmentSurvivesATabChange() {
        val coordinator = NavigationCoordinator(hostScope())
        val radio = TEST_RADIO_ID
        val favorite = testContactDto(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { FAVORITE_KEY_BYTE.toByte() },
            name = "Fav",
            isFavorite = true,
        )
        withSeededContactService(favorite) { service ->
            val probe = NodesSegmentProbe()
            runComposeUiTest {
                setContent {
                    ProductionBackHost(coordinator) {
                        AppShell(
                            coordinator = coordinator,
                            modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                            windowAdaptiveInfo = testAdaptiveInfo(COMPACT_WIDTH),
                            nodesContent = { NodesSegmentSlot(service = service, radio = radio, probe = probe) },
                        )
                    }
                }
                waitForIdle()
                coordinator.selectTab(AppTab.NODES)
                waitForIdle()
                onNodeWithTag(SEGMENT_TAG).assertTextEquals(NodeSegment.FAVORITES.raw)

                for (segment in RETAINED_SEGMENTS) {
                    checkNotNull(probe.viewModel).setSegment(segment)
                    waitForIdle()
                    coordinator.selectTab(AppTab.CHATS)
                    waitForIdle()
                    assertEquals(0, probe.compositions)
                    onNodeWithTag(SEGMENT_TAG).assertDoesNotExist()

                    coordinator.selectTab(AppTab.NODES)
                    waitForIdle()
                    assertEquals(1, probe.compositions)
                    assertEquals(segment, checkNotNull(probe.viewModel).listState.value.segment)
                    runBlocking { checkNotNull(probe.viewModel).load() }
                    assertEquals(segment, checkNotNull(probe.viewModel).listState.value.segment)
                    onNodeWithTag(SEGMENT_TAG).assertTextEquals(segment.raw)
                }
            }
        }
    }

    @Test
    fun tabSwitchKeepsDestinationStateAndClearedContactsStayGone() {
        val coordinator = NavigationCoordinator(hostScope())
        val chatContact = Uuid.normalized("a0000000-0000-0000-0000-0000000000a1")
        val staleContact = Uuid.normalized("b0000000-0000-0000-0000-0000000000b2")
        val staleRef = ContactRef.ById(staleContact)
        val chatTag = detailTag(ChatRoute.Direct(ContactRef.ById(chatContact)).conversationId)
        val pending = PendingConversationOpen<NotificationConversationOpen>()
        pending.markReady { open -> coordinator.openDirectNotification(open) }
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(COMPACT_WIDTH),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(LIST_TAG)) },
                        nodesContent = { Box(Modifier.fillMaxSize().testTag(NODES_TAG)) },
                        chatDetailContent = { route ->
                            var visits by rememberSaveable { mutableIntStateOf(0) }
                            BasicText(
                                text = visits.toString(),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag(detailTag(route.conversationId))
                                    .clickable { visits += 1 },
                            )
                        },
                        contactDetailContent = { contact, _ ->
                            Box(Modifier.fillMaxSize().testTag(contactTag(contact.routeKey)))
                        },
                    )
                }
            }
            waitForIdle()
            coordinator.navigateToChat(chatContact)
            waitForIdle()
            onNodeWithTag(chatTag).performClick()
            waitForIdle()
            onNodeWithTag(chatTag).assertTextEquals(RETAINED_VISIT)

            coordinator.selectTab(AppTab.NODES)
            coordinator.navigateToContactDetail(staleContact)
            waitForIdle()
            onNodeWithTag(contactTag(staleRef.routeKey)).assertIsDisplayed()

            coordinator.selectTab(AppTab.CHATS)
            waitForIdle()
            onNodeWithTag(chatTag).assertIsDisplayed()
            onNodeWithTag(chatTag).assertTextEquals(RETAINED_VISIT)

            coordinator.selectTab(AppTab.NODES)
            waitForIdle()
            onNodeWithTag(contactTag(staleRef.routeKey)).assertIsDisplayed()
            assertEquals(staleRef, coordinator.selectedContact.value)

            pending.submit(NotificationConversationOpen(ConversationKey.direct(chatContact).value))
            waitForIdle()
            onNodeWithTag(chatTag).assertIsDisplayed()
            onNodeWithTag(chatTag).assertTextEquals(RETAINED_VISIT)
            assertEquals(staleRef, coordinator.selectedContact.value)

            coordinator.selectTab(AppTab.NODES)
            waitForIdle()
            onNodeWithTag(contactTag(staleRef.routeKey)).assertIsDisplayed()

            coordinator.navigateToContacts()
            waitForIdle()
            onNodeWithTag(contactTag(staleRef.routeKey)).assertDoesNotExist()
            onNodeWithTag(NODES_TAG).assertIsDisplayed()
            assertNull(coordinator.selectedContact.value)

            coordinator.selectTab(AppTab.CHATS)
            waitForIdle()
            onNodeWithTag(chatTag).assertTextEquals(RETAINED_VISIT)
            coordinator.selectTab(AppTab.NODES)
            waitForIdle()
            onNodeWithTag(contactTag(staleRef.routeKey)).assertDoesNotExist()
            onNodeWithTag(NODES_TAG).assertIsDisplayed()
            assertNull(coordinator.selectedContact.value)

            coordinator.clearPerRadioSelection()
            waitForIdle()
            onNodeWithTag(contactTag(staleRef.routeKey)).assertDoesNotExist()
            assertNull(coordinator.selectedContact.value)
            assertNull(coordinator.chatsSelectedRoute.value)
            coordinator.selectTab(AppTab.CHATS)
            waitForIdle()
            onNodeWithTag(chatTag).assertDoesNotExist()
            onNodeWithTag(LIST_TAG).assertIsDisplayed()
            coordinator.selectTab(AppTab.NODES)
            waitForIdle()
            onNodeWithTag(contactTag(staleRef.routeKey)).assertDoesNotExist()
            onNodeWithTag(NODES_TAG).assertIsDisplayed()
            onNodeWithTag(chatTag).assertDoesNotExist()
        }
    }

    @Test
    fun selectedChatFilterSurvivesATabChange() {
        val coordinator = NavigationCoordinator(hostScope())
        val probe = ChatFilterProbe()
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(COMPACT_WIDTH),
                        chatsContent = { ChatFilterSlot(probe) },
                    )
                }
            }
            waitForIdle()
            onNodeWithTag(FILTER_TAG).assertTextEquals(ChatFilter.ALL.name)
            assertEquals(1, probe.compositions)

            for (filter in RETAINED_FILTERS) {
                checkNotNull(probe.viewModel).setFilter(filter)
                waitForIdle()
                onNodeWithTag(FILTER_TAG).assertTextEquals(filter.name)
                coordinator.selectTab(AppTab.MAP)
                waitForIdle()
                assertEquals(0, probe.compositions)
                onNodeWithTag(FILTER_TAG).assertDoesNotExist()

                coordinator.selectTab(AppTab.CHATS)
                waitForIdle()
                assertEquals(1, probe.compositions)
                assertEquals(filter, checkNotNull(probe.viewModel).state.value.filter)
                runBlocking { checkNotNull(probe.viewModel).reload() }
                assertEquals(filter, checkNotNull(probe.viewModel).state.value.filter)
                onNodeWithTag(FILTER_TAG).assertIsDisplayed()
                onNodeWithTag(FILTER_TAG).assertTextEquals(filter.name)
            }
        }
    }

    @Test
    fun selectedChatFilterSurvivesAWideTabChange() {
        val coordinator = NavigationCoordinator(hostScope())
        val probe = ChatFilterProbe()
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(WIDE_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(WIDE_WIDTH),
                        chatsContent = { ChatFilterSlot(probe) },
                        nodesContent = { Box(Modifier.fillMaxSize().testTag(WIDE_NODES_TAG)) },
                    )
                }
            }
            waitForIdle()
            onNodeWithTag(FILTER_TAG).assertTextEquals(ChatFilter.ALL.name)
            assertEquals(1, probe.compositions)

            for ((filter, tab) in WIDE_FILTER_TABS) {
                checkNotNull(probe.viewModel).setFilter(filter)
                waitForIdle()
                onNodeWithTag(FILTER_TAG).assertTextEquals(filter.name)
                coordinator.selectTab(tab)
                waitForIdle()
                assertEquals(0, probe.compositions)
                onNodeWithTag(FILTER_TAG).assertDoesNotExist()
                if (tab == AppTab.NODES) {
                    onNodeWithTag(WIDE_NODES_TAG).assertIsDisplayed()
                }

                coordinator.selectTab(AppTab.CHATS)
                waitForIdle()
                assertEquals(1, probe.compositions)
                assertEquals(filter, checkNotNull(probe.viewModel).state.value.filter)
                runBlocking { checkNotNull(probe.viewModel).reload() }
                assertEquals(filter, checkNotNull(probe.viewModel).state.value.filter)
                onNodeWithTag(FILTER_TAG).assertIsDisplayed()
                onNodeWithTag(FILTER_TAG).assertTextEquals(filter.name)
            }
        }
    }

    @Test
    fun selectedNodesSegmentSurvivesAWideTabChange() {
        val coordinator = NavigationCoordinator(hostScope())
        val radio = TEST_RADIO_ID
        val favorite = testContactDto(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { FAVORITE_KEY_BYTE.toByte() },
            name = "Fav",
            isFavorite = true,
        )
        withSeededContactService(favorite) { service ->
            val probe = NodesSegmentProbe()
            runComposeUiTest {
                setContent {
                    ProductionBackHost(coordinator) {
                        AppShell(
                            coordinator = coordinator,
                            modifier = Modifier.size(WIDE_WIDTH, WINDOW_HEIGHT),
                            windowAdaptiveInfo = testAdaptiveInfo(WIDE_WIDTH),
                            chatsContent = { Box(Modifier.fillMaxSize().testTag(WIDE_CHATS_TAG)) },
                            nodesContent = { NodesSegmentSlot(service = service, radio = radio, probe = probe) },
                        )
                    }
                }
                waitForIdle()
                coordinator.selectTab(AppTab.NODES)
                waitForIdle()
                onNodeWithTag(SEGMENT_TAG).assertTextEquals(NodeSegment.FAVORITES.raw)
                assertEquals(1, probe.compositions)

                for ((segment, tab) in WIDE_SEGMENT_TABS) {
                    checkNotNull(probe.viewModel).setSegment(segment)
                    waitForIdle()
                    onNodeWithTag(SEGMENT_TAG).assertTextEquals(segment.raw)
                    coordinator.selectTab(tab)
                    waitForIdle()
                    assertEquals(0, probe.compositions)
                    onNodeWithTag(SEGMENT_TAG).assertDoesNotExist()
                    if (tab == AppTab.CHATS) {
                        onNodeWithTag(WIDE_CHATS_TAG).assertIsDisplayed()
                    }

                    coordinator.selectTab(AppTab.NODES)
                    waitForIdle()
                    assertEquals(1, probe.compositions)
                    assertEquals(segment, checkNotNull(probe.viewModel).listState.value.segment)
                    runBlocking { checkNotNull(probe.viewModel).load() }
                    assertEquals(segment, checkNotNull(probe.viewModel).listState.value.segment)
                    onNodeWithTag(SEGMENT_TAG).assertIsDisplayed()
                    onNodeWithTag(SEGMENT_TAG).assertTextEquals(segment.raw)
                }
            }
        }
    }

    @Test
    fun selectedRxLogRouteSurvivesATabChange() {
        val coordinator = NavigationCoordinator(hostScope())
        val probe = RxLogCompositionProbe()
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(PHONE_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(PHONE_WIDTH),
                        toolsContent = { RxLogToolsSlot(probe) },
                    )
                }
            }
            waitForIdle()
            coordinator.selectTab(AppTab.TOOLS)
            waitForIdle()
            assertEquals(1, probe.compositions)
            chooseFloodOnly()

            coordinator.selectTab(AppTab.MAP)
            waitForIdle()
            assertEquals(0, probe.compositions)
            onNodeWithContentDescription(RX_FILTER).assertDoesNotExist()

            coordinator.selectTab(AppTab.CHATS)
            waitForIdle()
            assertEquals(0, probe.compositions)

            coordinator.selectTab(AppTab.TOOLS)
            waitForIdle()
            assertEquals(1, probe.compositions)
            assertFloodOnlyStillSelected()
        }
    }

    @Test
    fun selectedRxLogRouteSurvivesAWideTabChange() {
        val coordinator = NavigationCoordinator(hostScope())
        val probe = RxLogCompositionProbe()
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(WIDE_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(WIDE_WIDTH),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(WIDE_CHATS_TAG)) },
                        toolsContent = { RxLogToolsSlot(probe) },
                    )
                }
            }
            waitForIdle()
            coordinator.selectTab(AppTab.TOOLS)
            coordinator.selectTool(ToolSelection.RX_LOG)
            waitForIdle()
            onNodeWithTag(TOOLS_LIST_TAG).assertIsDisplayed()
            assertEquals(1, probe.compositions)
            chooseFloodOnly()

            coordinator.selectTab(AppTab.MAP)
            waitForIdle()
            assertEquals(0, probe.compositions)
            onNodeWithContentDescription(RX_FILTER).assertDoesNotExist()
            onNodeWithTag(TOOLS_LIST_TAG).assertDoesNotExist()

            coordinator.selectTab(AppTab.CHATS)
            waitForIdle()
            assertEquals(0, probe.compositions)
            onNodeWithTag(WIDE_CHATS_TAG).assertIsDisplayed()

            coordinator.selectTab(AppTab.TOOLS)
            waitForIdle()
            assertEquals(1, probe.compositions)
            onNodeWithTag(TOOLS_LIST_TAG).assertIsDisplayed()
            assertFloodOnlyStillSelected()
        }
    }

    @Test
    fun mapCalloutAndUnsavedCameraSurviveATabChange() {
        assertMapCalloutAndCameraSurvive(PHONE_WIDTH)
    }

    @Test
    fun mapCalloutAndUnsavedCameraSurviveAWideTabChange() {
        assertMapCalloutAndCameraSurvive(WIDE_WIDTH)
    }

    private fun assertMapCalloutAndCameraSurvive(width: androidx.compose.ui.unit.Dp) {
        val radio = TEST_RADIO_ID
        val contact = testContactDto(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { 0x11 },
            name = MAP_CONTACT_NAME,
            latitude = 37.7,
            longitude = -122.4,
        )
        withSeededContactService(contact) { service ->
            val prefs = InMemoryPreferencesStore()
            val renderer = MapRetentionRenderer(contact.id.value)
            val coordinator = NavigationCoordinator(hostScope())
            val probe = MapRetentionProbe()
            runComposeUiTest {
                setContent {
                    TestMetroHost(
                        assistedFactories = mapOf(
                            MapScreenViewModel::class to {
                                MapScreenViewModel.Factory { handle ->
                                    MapScreenViewModel(
                                        savedStateHandle = handle,
                                        contactService = { service },
                                        radioId = { radio },
                                        preferences = prefs,
                                    )
                                }
                            },
                        ),
                    ) {
                        ProductionBackHost(coordinator) {
                            AppShell(
                                coordinator = coordinator,
                                modifier = Modifier.size(width, WINDOW_HEIGHT),
                                windowAdaptiveInfo = testAdaptiveInfo(width),
                                mapContent = { MapRetentionSlot(probe, renderer) },
                            )
                        }
                    }
                }
                waitForIdle()
                assertEquals(0, probe.compositions)

                coordinator.selectTab(AppTab.MAP)
                waitForIdle()
                assertEquals(1, probe.compositions)
                onNodeWithTag(MAP_PAN_TAG).performClick()
                waitForIdle()
                onNodeWithTag(MAP_CAMERA_TAG).assertTextEquals(UNSAVED_CAMERA)
                onNodeWithTag(MAP_PIN_TAG).performClick()
                waitForIdle()
                onNodeWithText(MAP_CONTACT_NAME).assertIsDisplayed()

                coordinator.selectTab(AppTab.CHATS)
                waitForIdle()
                assertEquals(1, probe.compositions)
                onNodeWithText(MAP_CONTACT_NAME).assertDoesNotExist()
                onNodeWithTag(MAP_CAMERA_TAG).assertIsNotDisplayed()

                coordinator.selectTab(AppTab.MAP)
                waitForIdle()
                assertEquals(1, probe.compositions)
                onNodeWithText(MAP_CONTACT_NAME).assertIsDisplayed()
                onNodeWithTag(MAP_CAMERA_TAG).assertTextEquals(UNSAVED_CAMERA)
                runBlocking {
                    assertEquals(null, prefs.getString(PersistenceKeys.MAP_CAMERA_REGION))
                }
            }
        }
    }

    private fun withSeededContactService(contact: ContactDto, block: (ContactService) -> Unit) {
        val runtime = TestRustRuntime("compact-destination-host-")
        try {
            runBlocking {
                runtime.seedBackup(
                    devices = listOf(testDeviceDto(radioID = contact.radioID, publicKey = ByteArray(32) { 0x01 })),
                    contacts = listOf(contact),
                )
            }
            block(ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host))
        } finally {
            runtime.close()
        }
    }

    @Composable
    private fun MapRetentionSlot(probe: MapRetentionProbe, renderer: MapRetentionRenderer) {
        DisposableEffect(Unit) {
            probe.compositions += 1
            onDispose { probe.compositions -= 1 }
        }
        CompositionLocalProvider(LocalMapLibreHostRenderer provides renderer) {
            MapScreen()
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.chooseFloodOnly() {
        onNodeWithContentDescription(RX_FILTER).performClick()
        waitForIdle()
        onNodeWithText(RX_FLOOD_ONLY).assertIsNotSelected()
        onNodeWithText(RX_FLOOD_ONLY).performClick()
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.assertFloodOnlyStillSelected() {
        onNodeWithContentDescription(RX_FILTER).performClick()
        waitForIdle()
        onNodeWithText(RX_FLOOD_ONLY).assertIsSelected()
        onNodeWithText(RX_DIRECT_ONLY).assertIsNotSelected()
    }

    @Test
    fun shellBreaksStayAtTheMeasuredWidths() {
        val coordinator = NavigationCoordinator(hostScope())
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(COMPACT_WIDTH),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag(detailTag(route.conversationId)))
                        },
                    )
                }
            }
            val convA = ChatRoute.Direct(ContactRef.ById(CONTACT_A_ID)).conversationId
            coordinator.navigateToChat(CONTACT_A_ID)
            waitForIdle()
            onNodeWithTag(detailTag(convA)).assertIsDisplayed()
            onNodeWithTag(LIST_TAG).assertDoesNotExist()
        }
        runComposeUiTest {
            setContent {
                ProductionBackHost(coordinator) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(WIDE_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(WIDE_WIDTH),
                        chatsContent = { Box(Modifier.fillMaxSize().testTag(LIST_TAG)) },
                        chatDetailContent = { route ->
                            Box(Modifier.fillMaxSize().testTag(detailTag(route.conversationId)))
                        },
                    )
                }
            }
            waitForIdle()
            onNodeWithTag(LIST_TAG).assertIsDisplayed()
            onNodeWithTag(detailTag(ChatRoute.Direct(ContactRef.ById(CONTACT_A_ID)).conversationId)).assertIsDisplayed()
        }
    }

    @Test
    fun systemBackOnANodeSheetReturnsToTheOpenContact() {
        val coordinator = NavigationCoordinator(hostScope())
        lateinit var backInput: DirectNavigationEventInput
        runComposeUiTest {
            coordinator.pushModal(ShellSheetRoute.ShareMyContact)
            setContent {
                val modalStack by coordinator.modalStack.collectAsState()
                ProductionBackHost(
                    coordinator = coordinator,
                    onInput = { backInput = it },
                    modalStack = modalStack,
                ) {
                    AppShell(
                        coordinator = coordinator,
                        modifier = Modifier.size(COMPACT_WIDTH, WINDOW_HEIGHT),
                        windowAdaptiveInfo = testAdaptiveInfo(COMPACT_WIDTH),
                        nodesContent = { Box(Modifier.fillMaxSize().testTag(NODES_TAG)) },
                        contactDetailContent = { contact, _ ->
                            Box(Modifier.fillMaxSize().testTag(contactTag(contact.routeKey)))
                        },
                    )
                }
            }
            waitForIdle()
            coordinator.navigateToContactDetail(CONTACT_ID)
            waitForIdle()
            onNodeWithTag(contactTag(ContactRef.ById(CONTACT_ID).routeKey)).assertIsDisplayed()

            backInput.backCompleted()
            waitForIdle()
            assertTrue(coordinator.modalStack.value.isEmpty())
            onNodeWithTag(contactTag(ContactRef.ById(CONTACT_ID).routeKey)).assertIsDisplayed()
            assertEquals(ContactRef.ById(CONTACT_ID), coordinator.selectedContact.value)

            backInput.backCompleted()
            waitForIdle()
            assertNull(coordinator.selectedContact.value)
            onNodeWithTag(NODES_TAG).assertIsDisplayed()
        }
    }

    private fun hostScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Composable
    private fun ProductionBackHost(
        coordinator: NavigationCoordinator,
        onInput: (DirectNavigationEventInput) -> Unit = {},
        modalStack: List<ShellModalRoute> = emptyList(),
        content: @Composable () -> Unit,
    ) {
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
            LocalShellModalActive provides modalStack.isNotEmpty(),
        ) {
            content()
            if (modalStack.isNotEmpty()) {
                val backState = androidx.navigationevent.compose.rememberNavigationEventState(
                    androidx.navigationevent.NavigationEventInfo.None,
                )
                androidx.navigationevent.compose.NavigationBackHandler(
                    state = backState,
                    isBackEnabled = true,
                    onBackCompleted = { coordinator.popModal() },
                )
            }
        }
    }

    private fun predictiveDrag(progress: Float): NavigationEvent =
        NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = progress)

    private fun detailTag(conversationId: String): String = "chat-$conversationId"

    private fun contactTag(contactId: String): String = "contact-$contactId"

    @Composable
    private fun NodesSegmentSlot(service: ContactService, radio: Uuid, probe: NodesSegmentProbe) {
        var savedSegmentRaw by rememberSaveable { mutableStateOf(NodeSegment.FAVORITES.raw) }
        val viewModel = remember {
            ContactListScreenViewModel(
                contactServiceProvider = { service },
                radioIdProvider = { radio },
                errorText = { LIST_ERROR },
            ).also { vm ->
                vm.setSegment(NodeSegment.entries.first { it.raw == savedSegmentRaw })
            }
        }
        DisposableEffect(viewModel) {
            probe.compositions += 1
            probe.viewModel = viewModel
            onDispose {
                probe.compositions -= 1
                viewModel.close()
            }
        }
        LaunchedEffect(viewModel) { viewModel.load() }
        val segment by viewModel.listState.collectAsState()
        LaunchedEffect(segment.segment.raw) { savedSegmentRaw = segment.segment.raw }
        BasicText(
            text = segment.segment.raw,
            modifier = Modifier.fillMaxSize().testTag(SEGMENT_TAG),
        )
    }

    @Composable
    private fun RxLogToolsSlot(probe: RxLogCompositionProbe) {
        val role = LocalShellContentRole.current
        if (role == ShellContentRole.WideList) {
            Box(Modifier.fillMaxSize().testTag(TOOLS_LIST_TAG))
            return
        }
        DisposableEffect(Unit) {
            probe.compositions += 1
            onDispose { probe.compositions -= 1 }
        }
        RxLogScreen(store = null, radioId = { null }, onBack = {})
    }

    @Composable
    private fun ChatFilterSlot(probe: ChatFilterProbe) {
        val scope = rememberCoroutineScope()
        var savedFilterName by rememberSaveable { mutableStateOf(ChatFilter.ALL.name) }
        val viewModel = remember(scope) {
            ConversationListScreenViewModel(
                errorMessages = { ChatErrorMessages.developerEnglish() },
            ).also { vm ->
                vm.setFilter(ChatFilter.valueOf(savedFilterName))
            }
        }
        DisposableEffect(viewModel) {
            probe.compositions += 1
            probe.viewModel = viewModel
            onDispose {
                probe.compositions -= 1
                if (probe.viewModel === viewModel) probe.viewModel = null
            }
        }
        LaunchedEffect(viewModel) { viewModel.reload() }
        val filter by viewModel.state.collectAsState()
        LaunchedEffect(filter.filter.name) { savedFilterName = filter.filter.name }
        BasicText(
            text = filter.filter.name,
            modifier = Modifier.fillMaxSize().testTag(FILTER_TAG),
        )
    }

    private companion object {
        const val LIST_TAG = "chats-list"
        const val NODES_TAG = "nodes-list"
        const val DISCOVERY_TAG = "nodes-discovery"
        const val SEGMENT_TAG = "nodes-segment"
        const val FILTER_TAG = "chat-filter"
        const val WIDE_NODES_TAG = "wide-nodes"
        const val WIDE_CHATS_TAG = "wide-chats"
        const val TOOLS_LIST_TAG = "tools-list"
        const val RX_FILTER = "Filter"
        const val RX_FLOOD_ONLY = "Flood Only"
        const val RX_DIRECT_ONLY = "Direct Only"
        const val MAP_CAMERA_TAG = "map-camera"
        const val MAP_PAN_TAG = "map-pan"
        const val MAP_PIN_TAG = "map-pin"
        const val MAP_CONTACT_NAME = "Map Pin Charlie"
        const val UNSAVED_CAMERA = "unsaved-pan"
        val PHONE_WIDTH = 400.dp
        val WIDE_SEGMENT_TABS = listOf(
            NodeSegment.REPEATERS to AppTab.CHATS,
            NodeSegment.ROOMS to AppTab.MAP,
            NodeSegment.CONTACTS to AppTab.CHATS,
        )
        val WIDE_FILTER_TABS = listOf(
            ChatFilter.DIRECT_MESSAGES to AppTab.MAP,
            ChatFilter.CHANNELS to AppTab.NODES,
            ChatFilter.ROOMS to AppTab.MAP,
            ChatFilter.UNREAD to AppTab.NODES,
        )
        val RETAINED_FILTERS = listOf(
            ChatFilter.DIRECT_MESSAGES,
            ChatFilter.CHANNELS,
            ChatFilter.ROOMS,
            ChatFilter.UNREAD,
        )
        val CONTACT_ID = Uuid.normalized("B0000000-0000-0000-0000-000000000001")
        val CONTACT_A_ID = Uuid.normalized("B0000000-0000-0000-0000-00000000000A")
        val CONTACT_B_ID = Uuid.normalized("B0000000-0000-0000-0000-00000000000B")
        const val LIST_ERROR = "list fail"
        const val FAVORITE_KEY_BYTE = 0x21
        val RETAINED_SEGMENTS = listOf(NodeSegment.REPEATERS, NodeSegment.ROOMS, NodeSegment.CONTACTS)
        const val RETAINED_VISIT = "1"
        const val DRAG_PROGRESS = 0.45f
        val COMPACT_WIDTH = (SidebarLayout.SIDEBAR_TILEABLE_MIN_WIDTH_DP - 1).dp
        val WIDE_WIDTH = SidebarLayout.SIDEBAR_TILEABLE_MIN_WIDTH_DP.dp
        val WINDOW_HEIGHT = 800.dp

        private fun testAdaptiveInfo(width: androidx.compose.ui.unit.Dp): WindowAdaptiveInfo = WindowAdaptiveInfo(
            windowSizeClass = WindowSizeClass.BREAKPOINTS_V2.computeWindowSizeClass(
                widthDp = width.value,
                heightDp = WINDOW_HEIGHT.value,
            ),
            windowPosture = Posture(),
        )
    }
}

private class NodesSegmentProbe {
    var viewModel: ContactListScreenViewModel? = null
    var compositions: Int = 0
}

private class ChatFilterProbe {
    var viewModel: ConversationListScreenViewModel? = null
    var compositions: Int = 0
}

private class RxLogCompositionProbe {
    var compositions: Int = 0
}

private class MapRetentionProbe {
    var compositions: Int = 0
}

private class MapRetentionRenderer(private val contactId: String) : MapLibreHostRenderer {
    private val cameraLabel = mutableStateOf(RESTORED_CAMERA)

    @Composable
    override fun Host(config: MapHostConfig, modifier: Modifier) {
        Column(modifier) {
            BasicText(text = cameraLabel.value, modifier = Modifier.testTag(MAP_CAMERA_TAG))
            Box(
                Modifier
                    .clickable { cameraLabel.value = UNSAVED_CAMERA }
                    .testTag(MAP_PAN_TAG),
            ) {
                BasicText(text = "Pan map")
            }
            if (config.points.any { it.id == contactId }) {
                Box(
                    Modifier
                        .clickable { config.onPointClick?.invoke(contactId) }
                        .testTag(MAP_PIN_TAG),
                ) {
                    BasicText(text = "Show pin")
                }
            }
        }
    }

    private companion object {
        const val MAP_CAMERA_TAG = "map-camera"
        const val MAP_PAN_TAG = "map-pan"
        const val MAP_PIN_TAG = "map-pin"
        const val RESTORED_CAMERA = "restored"
        const val UNSAVED_CAMERA = "unsaved-pan"
    }
}

private val TEST_RADIO_ID: Uuid = Uuid.normalized("A0000000-0000-0000-0000-000000000099")
