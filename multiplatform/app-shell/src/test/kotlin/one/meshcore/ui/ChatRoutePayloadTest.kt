package one.meshcore.ui

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.ChatScrollDeliveryMode
import one.meshcore.chat.Conversation
import one.meshcore.chat.GlobalMessageSearchHit
import one.meshcore.chat.SearchConversationKind
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ui.ContactDetailScreenViewModel
import one.meshcore.contact.ui.ContactListScreenViewModel
import one.meshcore.map.ui.MapScreenViewModel
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.NavKey
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.backStackOf
import one.meshcore.navigation.navigateToChannel
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.navigateToContactDetailFromChat
import one.meshcore.navigation.navigateToRoom
import one.meshcore.navigation.navigationIdentity
import one.meshcore.navigation.pop
import one.meshcore.navigation.popModal
import one.meshcore.navigation.presentOverlay
import one.meshcore.navigation.push
import one.meshcore.navigation.reconcileSelectedChatRoute
import one.meshcore.navigation.selectTab
import one.meshcore.navigation.stageChannelLink
import one.meshcore.navigation.stageContactLink
import one.meshcore.navigation.stageHashtagLink
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.ui.SettingsHubScreenViewModel
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.tools.ui.ToolsHubScreenViewModel
import one.meshcore.uitesting.InertBleScanController
import one.meshcore.uitesting.InertConnectionActions
import one.meshcore.uitesting.TestLifecycleOwner
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRoutePayloadTest {
    @Test
    fun matchingContactRefreshesTheOpenRouteTitle() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val contact = ChatFixtures.contact("Renamed", id = ChatFixtures.CONTACT, lastMessageDate = 1.0)
        nav.navigateToChat(contact.id.value, displayTitle = "Old name")
        val conversations = listOf(Conversation.Direct(contact))
        nav.reconcileSelectedChatRoute(setOf(contact.id)) { it.refreshedPayload(conversations) }
        assertEquals("Renamed", nav.chatsSelectedRoute.value?.displayTitle)
    }

    @Test
    fun matchedDisconnectedRoomClosesSelectionAndStagesAuthentication() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val room = ChatFixtures.room("Room")
        nav.navigateToRoom(room.id.value, displayTitle = room.name)
        val conversations = listOf(Conversation.Room(room.copy(isConnected = false)))
        nav.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(conversations) }
        assertEquals(listOf(ShellOverlayRoute.RoomAuth(room.id.value)), nav.modalStack.value)
        assertNull(nav.chatsSelectedRoute.value)
        assertTrue(nav.backStackOf(AppTab.CHATS).isEmpty())
    }

    @Test
    fun refreshUnderContactInfoKeepsStackDepthAndPendingNotificationIdentity() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val contact = ChatFixtures.contact("Updated", id = ChatFixtures.CONTACT, lastMessageDate = 1.0)
        val messageID = ChatFixtures.freshUuid()
        nav.navigateToChat(contact.id.value, scrollToMessageId = messageID.value, displayTitle = "Old")
        val request = nav.pendingScrollTarget.value
        nav.navigateToContactDetailFromChat(contact.id.value)
        val depth = nav.backStackOf(AppTab.CHATS).size
        nav.selectTab(AppTab.NODES)
        nav.reconcileSelectedChatRoute(setOf(contact.id)) { it.refreshedPayload(listOf(Conversation.Direct(contact))) }
        assertEquals(AppTab.NODES, nav.selectedTab.value)
        assertSame(request, nav.pendingScrollTarget.value)
        assertEquals(depth, nav.backStackOf(AppTab.CHATS).size)
        assertEquals("Updated", (nav.backStackOf(AppTab.CHATS).first() as NavKey.ChatDetail).route.displayTitle)
        nav.pop(AppTab.CHATS)
        assertEquals("Updated", nav.chatsSelectedRoute.value?.displayTitle)
    }

    @Test
    fun channelRenamePreservesItsIdentityAndScrollRequest() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val channel = ChatFixtures.channel("Updated")
        nav.navigateToChannel(
            channel.id.value,
            scrollToMessageId = ChatFixtures.freshUuid().value,
            displayTitle = "Old",
        )
        val request = nav.pendingScrollTarget.value
        nav.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(listOf(Conversation.Channel(channel))) }
        assertSame(request, nav.pendingScrollTarget.value)
        assertEquals(ChatRoute.Channel(channel.id.value, "Updated"), nav.chatsSelectedRoute.value)
        assertEquals(1, nav.backStackOf(AppTab.CHATS).size)
    }

    @Test
    fun snapshotRoomAuthenticationKeepsTheCurrentTabAndClearsAllChatsHistory() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val room = ChatFixtures.room("Room")
        nav.navigateToChat(ChatFixtures.CONTACT.value)
        nav.navigateToRoom(room.id.value)
        nav.selectTab(AppTab.NODES)
        nav.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(listOf(Conversation.Room(room))) }
        assertEquals(AppTab.NODES, nav.selectedTab.value)
        assertEquals(listOf(ShellOverlayRoute.RoomAuth(room.id.value)), nav.modalStack.value)
        assertTrue(nav.backStackOf(AppTab.CHATS).isEmpty())
        assertNull(nav.chatsSelectedRoute.value)
        nav.popModal()
        nav.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(listOf(Conversation.Room(room))) }
        assertTrue(nav.modalStack.value.isEmpty())
    }

    @Test
    fun explicitDisconnectedRoomTapSelectsChatsAndDoesNotRestoreAnOlderChat() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.navigateToChat(ChatFixtures.CONTACT.value)
        nav.selectTab(AppTab.NODES)
        nav.navigateToRoom("room", isConnected = false)
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        assertEquals(listOf(ShellOverlayRoute.RoomAuth("room")), nav.modalStack.value)
        assertNull(nav.chatsSelectedRoute.value)
        assertTrue(nav.backStackOf(AppTab.CHATS).isEmpty())
    }

    @Test
    fun missingRoomRowClosesWithoutInventingADisconnection() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.navigateToRoom("room")
        nav.reconcileSelectedChatRoute(null) { null }
        assertNull(nav.chatsSelectedRoute.value)
        assertTrue(nav.modalStack.value.isEmpty())
    }

    @Test
    fun alreadyDisconnectedRoomPayloadDoesNotTriggerAuthenticationAgain() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val session = ChatFixtures.room("Room")
        val route = ChatRoute.Room(session.id.value, session.name, isConnected = session.isConnected)
        nav.push(AppTab.CHATS, NavKey.ChatDetail(route))
        nav.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(listOf(Conversation.Room(session))) }
        assertTrue(nav.modalStack.value.isEmpty())
        assertEquals(route, nav.chatsSelectedRoute.value)
    }

    @Test
    fun connectedRoomPayloadRefreshesWithoutAffectingNavigationIdentity() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val session = ChatFixtures.room("Room").copy(isConnected = true)
        nav.navigateToRoom(session.id.value)
        nav.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(listOf(Conversation.Room(session))) }
        val updated = session.copy(
            name = "Updated",
            permissionLevel = one.meshcore.model.RoomPermissionLevel.READ_WRITE,
        )
        nav.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(listOf(Conversation.Room(updated))) }
        val route = nav.chatsSelectedRoute.value as ChatRoute.Room
        assertTrue(route.isConnected)
        assertEquals("Updated", route.displayTitle)
        assertEquals(ChatRoute.Room(session.id.value), route.navigationIdentity())
        assertTrue(nav.modalStack.value.isEmpty())
    }

    @Test
    fun reopeningARefreshedRoomDoesNotPushTheSameDestinationAgain() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val session = ChatFixtures.room("Room").copy(isConnected = true)
        nav.navigateToRoom(session.id.value)
        nav.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(listOf(Conversation.Room(session))) }
        nav.navigateToRoom(session.id.value)
        assertEquals(1, nav.backStackOf(AppTab.CHATS).size)
        assertEquals(session.id.value, (nav.chatsSelectedRoute.value as ChatRoute.Room).sessionId)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class SavedHistoryTabRetentionTest {
    @Test
    fun mapHidesSavedHistoryAndNodesRestoresIt() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val runtime = TestRustRuntime("saved-history-tab-retention-")
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000099")
        val contact = testContactDto(
            id = Uuid.random(),
            radioID = radioId,
            publicKey = ByteArray(32) { 0x11 },
            name = CONTACT_NAME,
        )
        runBlocking {
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x01 })),
                contacts = listOf(contact),
            )
        }
        val coordinator = NavigationCoordinator(scope)
        val contactService = ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host)
        val connectionState = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Disconnected.Idle)
        try {
            setContent {
                TestMetroHost(
                    viewModelProviders = mapOf(
                        SettingsHubScreenViewModel::class to { SettingsHubScreenViewModel() },
                        ToolsHubScreenViewModel::class to { ToolsHubScreenViewModel() },
                    ),
                    assistedFactories = mapOf(
                        ConversationListScreenViewModel::class to {
                            ConversationListScreenViewModel.Factory { handle ->
                                ConversationListScreenViewModel(
                                    savedStateHandle = handle,
                                    contactService = { contactService },
                                    radioId = { contact.radioID },
                                    connectionState = connectionState,
                                )
                            }
                        },
                        ContactListScreenViewModel::class to {
                            ContactListScreenViewModel.Factory { handle ->
                                ContactListScreenViewModel(
                                    savedStateHandle = handle,
                                    contactServiceProvider = { contactService },
                                    radioIdProvider = { contact.radioID },
                                    connectionState = connectionState,
                                )
                            }
                        },
                        MapScreenViewModel::class to {
                            MapScreenViewModel.Factory { handle ->
                                MapScreenViewModel(
                                    savedStateHandle = handle,
                                    contactService = { contactService },
                                    radioId = { contact.radioID },
                                    preferences = InMemoryPreferencesStore(),
                                )
                            }
                        },
                        AppRootViewModel::class to {
                            AppRootViewModel.Factory { handle ->
                                shellViewModel(coordinator, contactService, runtime, scope, contact.radioID, handle)
                            }
                        },
                    ),
                    manualFactories = mapOf(
                        ContactDetailScreenViewModel.Factory::class to {
                            object : ContactDetailScreenViewModel.Factory {
                                override fun create(
                                    contactId: String,
                                    savedStateHandle: androidx.lifecycle.SavedStateHandle,
                                ) = ContactDetailScreenViewModel(
                                    contactId = contactId,
                                    savedStateHandle = savedStateHandle,
                                    contactService = { contactService },
                                    radioIdProvider = { contact.radioID },
                                )
                            }
                        },
                    ),
                ) {
                    SavedHistoryHost {
                        AppRoot(
                            initialOnboardingComplete = true,
                            modifier = Modifier.size(WINDOW_WIDTH, WINDOW_HEIGHT),
                        )
                    }
                }
            }
            coordinator.navigateToContactDetail(contact.id.value)
            waitForIdle()
            waitUntil(timeoutMillis = WAIT_MILLIS) {
                onAllNodesWithText(CONTACT_NAME).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(HISTORY).performScrollTo().performClick()
            waitUntil(timeoutMillis = WAIT_MILLIS) {
                onAllNodesWithText(EMPTY_HISTORY).fetchSemanticsNodes().isNotEmpty()
            }

            coordinator.selectTab(AppTab.MAP)
            waitForIdle()
            val onMap = onAllNodesWithText(EMPTY_HISTORY).fetchSemanticsNodes().size
            assertTrue(
                onMap == 0,
                "saved history on map hits=$onMap tab=${coordinator.selectedTab.value}",
            )

            coordinator.selectTab(AppTab.NODES)
            waitForIdle()
            val restored = onAllNodesWithText(EMPTY_HISTORY).fetchSemanticsNodes().size
            assertEquals(contact.id.value, coordinator.selectedContactId.value)
            assertTrue(restored == 1, "saved history restored hits=$restored")
        } finally {
            scope.cancel()
            runtime.close()
        }
    }

    private fun shellViewModel(
        coordinator: NavigationCoordinator,
        service: ContactService,
        runtime: TestRustRuntime,
        scope: CoroutineScope,
        radioId: Uuid,
        handle: androidx.lifecycle.SavedStateHandle,
    ): AppRootViewModel {
        val prefs = InMemoryPreferencesStore()
        return AppRootViewModel(
            coordinator = coordinator,
            onboarding = OnboardingStateStore(prefs),
            preferences = prefs,
            savedStateHandle = handle,
            bleScan = InertBleScanController(),
            actions = InertConnectionActions(),
            initialOnboardingComplete = true,
            contactStore = service.store,
            activePartition = one.meshcore.settings.ActivePartitionTracker(
                rustHostProvider = runtime.hostProvider,
                scope = scope,
                preferences = prefs,
                liveRadioId = { radioId },
            ),
        )
    }

    private companion object {
        const val CONTACT_NAME = "Harbor"
        const val HISTORY = "Telemetry History"
        const val EMPTY_HISTORY = "Connect to this node at least once to see history."
        const val WAIT_MILLIS = 5_000L
        val WINDOW_WIDTH = 400.dp
        val WINDOW_HEIGHT = 800.dp
    }
}

@Composable
private fun SavedHistoryHost(content: @Composable () -> Unit) {
    val lifecycleOwner = remember { TestLifecycleOwner() }
    val navigationOwner = rememberNavigationEventDispatcherOwner()
    CompositionLocalProvider(
        LocalLifecycleOwner provides lifecycleOwner,
        LocalNavigationEventDispatcherOwner provides navigationOwner,
    ) {
        content()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class StagedSheetTeardownTest {
    private val channelLink = MeshCoreDeepLink.Channel(name = "Ops", secret = ByteArray(CHANNEL_SECRET_BYTES) { 0x11 })
    private val contactLink = MeshCoreDeepLink.Contact(
        name = "Alice",
        publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x22 },
        type = ContactType.CHAT,
    )

    @Test
    fun dismissingTheJoinFromLinkSheetPopsItFromModalStack() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.stageChannelLink(channelLink)
        assertEquals(listOf(ShellSheetRoute.JoinChannelLink(channelLink)), nav.modalStack.value)

        assertTrue(nav.popModal())

        assertTrue(nav.modalStack.value.isEmpty())
    }

    @Test
    fun dismissingTheAddContactSheetPopsItFromModalStack() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.stageContactLink(contactLink)

        assertTrue(nav.popModal())

        assertTrue(nav.modalStack.value.isEmpty())
    }

    @Test
    fun dismissingTheHashtagSheetPopsItFromModalStack() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.stageHashtagLink("#ops")

        assertTrue(nav.popModal())

        assertTrue(nav.modalStack.value.isEmpty())
    }

    @Test
    fun dismissingTheRoomAuthSheetPopsItFromModalStack() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.navigateToRoom(sessionId = "room-1", isConnected = false)
        assertEquals(listOf(ShellOverlayRoute.RoomAuth("room-1")), nav.modalStack.value)

        assertTrue(nav.popModal())

        assertTrue(nav.modalStack.value.isEmpty())
    }

    @Test
    fun aDifferentModalDoesNotClobberAnUnrelatedStagedLink() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.stageChannelLink(channelLink)

        nav.presentOverlay(ShellOverlayRoute.AddContact)
        nav.stageChannelLink(channelLink)

        assertTrue(nav.modalStack.value.contains(ShellSheetRoute.JoinChannelLink(channelLink)))
    }

    @Test
    fun theSameLinkRestagesCleanlyAfterPop() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        var staged = 0
        backgroundScope.launch {
            nav.modalStack.collect { stack ->
                if (stack.any { it is ShellSheetRoute.JoinChannelLink }) staged++
            }
        }

        nav.stageChannelLink(channelLink)
        nav.stageChannelLink(channelLink)
        assertEquals(1, staged)

        nav.popModal()
        nav.stageChannelLink(channelLink)
        assertEquals(2, staged)
    }

    @Test
    fun openGlobalSearchHitRoutesDirectChannelConnectedAndDisconnectedRooms() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val dmMsg = Uuid.random()
        val channelMsg = Uuid.random()
        val roomMsg = Uuid.random()
        val roomId = Uuid.random()
        val disconnectedRoom = Conversation.Room(
            one.meshcore.testing.testRoomSessionDto(
                id = roomId,
                name = "OfflineLobby",
                isConnected = false,
            ),
        )

        nav.openGlobalSearchHit(
            hit = GlobalMessageSearchHit(
                id = dmMsg,
                conversationID = Uuid.normalized("00000000-0000-4000-8000-000000000001"),
                conversationKind = SearchConversationKind.DIRECT,
                channelIndex = null,
                conversationTitle = "Alice",
                senderName = "Alice",
                authorKeyPrefix = null,
                isOutgoing = false,
                text = "beacon",
                sortDate = 100.0,
                timestamp = 100L,
            ),
            queryTokens = listOf("beacon"),
            conversations = listOf(disconnectedRoom),
        )
        assertEquals(ChatScrollDeliveryMode.CENTERED_WINDOW, nav.pendingScrollTarget.value?.deliveryMode)
        assertEquals(listOf("beacon"), nav.pendingScrollTarget.value?.highlightTokens)

        nav.openGlobalSearchHit(
            hit = GlobalMessageSearchHit(
                id = channelMsg,
                conversationID = Uuid.normalized("00000000-0000-4000-8000-000000000002"),
                conversationKind = SearchConversationKind.CHANNEL,
                channelIndex = 1,
                conversationTitle = "#ops",
                senderName = "Bob",
                authorKeyPrefix = null,
                isOutgoing = false,
                text = "supply",
                sortDate = 200.0,
                timestamp = 200L,
            ),
            queryTokens = listOf("supply"),
            conversations = listOf(disconnectedRoom),
        )
        assertEquals(
            ChatRoute.Channel("00000000-0000-4000-8000-000000000002", displayTitle = "#ops"),
            nav.chatsSelectedRoute.value,
        )
        assertEquals(ChatScrollDeliveryMode.CENTERED_WINDOW, nav.pendingScrollTarget.value?.deliveryMode)

        nav.openGlobalSearchHit(
            hit = GlobalMessageSearchHit(
                id = roomMsg,
                conversationID = roomId,
                conversationKind = SearchConversationKind.ROOM,
                channelIndex = null,
                conversationTitle = "OfflineLobby",
                senderName = "Sam",
                authorKeyPrefix = null,
                isOutgoing = false,
                text = "offline",
                sortDate = 300.0,
                timestamp = 300L,
            ),
            queryTokens = listOf("offline"),
            conversations = listOf(disconnectedRoom),
        )
        assertTrue(nav.modalStack.value.isEmpty())
        assertEquals(
            ChatRoute.Room(roomId.value, displayTitle = "OfflineLobby", isConnected = false),
            nav.chatsSelectedRoute.value,
        )
        assertEquals(roomMsg, nav.pendingScrollTarget.value?.messageID)
        assertEquals(listOf("offline"), nav.pendingScrollTarget.value?.highlightTokens)
    }

    private companion object {
        const val CHANNEL_SECRET_BYTES = 16
        const val PUBLIC_KEY_BYTES = 32
    }
}
