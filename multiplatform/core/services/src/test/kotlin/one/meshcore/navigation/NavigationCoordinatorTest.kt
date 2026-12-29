package one.meshcore.navigation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PreferencesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NavigationCoordinatorTest {

    @Test
    fun `re-entering a tab whose top is a chat keeps the bar hidden, popping it restores`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            nav.navigateToChat(testUuid(1))
            assertFalse(nav.tabBarVisible.value)
            nav.selectTab(AppTab.MAP)
            assertEquals(AppTab.MAP, nav.selectedTab.value)
            assertTrue(nav.tabBarVisible.value)
            nav.selectTab(AppTab.CHATS)
            assertFalse(nav.tabBarVisible.value)
            assertTrue(nav.pop(AppTab.CHATS))
            assertNull(nav.chatsSelectedRoute.value)
            assertTrue(nav.tabBarVisible.value)
        }

    @Test
    fun `navigateToChat sets route, tab, and hides the tab bar`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val msgId = Uuid.normalized("10000000-0000-4000-8000-000000000001")
        val contact = ContactRef.ByPublicKey("aa".repeat(32))
        nav.selectTab(AppTab.NODES)
        nav.navigateToChat(contact, scrollToMessageId = msgId)
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        assertEquals(ChatRoute.Direct(contact), nav.chatsSelectedRoute.value)
        assertEquals(msgId, nav.pendingScrollTarget.value?.messageID)
        assertFalse(nav.tabBarVisible.value)
        assertEquals(listOf(NavKey.ChatDetail(ChatRoute.Direct(contact))), nav.backStackOf(AppTab.CHATS))
    }

    @Test
    fun `navigateToChannel sets channel route and Chats tab`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val msgId = Uuid.normalized("10000000-0000-4000-8000-000000000002")
        val channelId = testUuid(10)
        nav.navigateToChannel(channelId, scrollToMessageId = msgId)
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        assertEquals(ChatRoute.Channel(ChannelRef.ById(channelId)), nav.chatsSelectedRoute.value)
        assertEquals(msgId, nav.pendingScrollTarget.value?.messageID)
    }

    @Test
    fun `navigateToRoom sets room route and Chats tab`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        nav.navigateToRoom("session-1")
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        assertEquals(ChatRoute.Room("session-1"), nav.chatsSelectedRoute.value)
        assertFalse(nav.tabBarVisible.value)
        assertEquals(listOf(NavKey.ChatDetail(ChatRoute.Room("session-1"))), nav.backStackOf(AppTab.CHATS))
        assertTrue(nav.canHandleSystemBack())
    }

    @Test
    fun `navigateToRoom with isConnected false pushes RoomAuth instead of opening`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            nav.navigateToRoom("session-1", isConnected = false)
            assertEquals(listOf(ShellOverlayRoute.RoomAuth("session-1")), nav.modalStack.value)
            assertNull(nav.chatsSelectedRoute.value)
            assertTrue(nav.backStackOf(AppTab.CHATS).isEmpty())
        }

    @Test
    fun `navigateToRoom with allowDisconnectedHistory true opens offline room with pending scroll`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            val msgId = Uuid.random()
            nav.navigateToRoom(
                sessionId = "session-1",
                displayTitle = "Lobby",
                isConnected = false,
                scrollToMessageId = msgId,
                allowDisconnectedHistory = true,
                highlightTokens = listOf("beacon"),
            )
            assertTrue(nav.modalStack.value.isEmpty())
            assertEquals(
                ChatRoute.Room("session-1", displayTitle = "Lobby", isConnected = false),
                nav.chatsSelectedRoute.value,
            )
            assertEquals(msgId, nav.pendingScrollTarget.value?.messageID)
            assertEquals(listOf("beacon"), nav.pendingScrollTarget.value?.highlightTokens)
        }

    @Test
    fun `clearChatRouteIfMatching pops only the open matching conversation`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val alice = ContactRef.ById(testUuid(11))
        val bob = ContactRef.ById(testUuid(12))
        nav.navigateToChat(alice)
        nav.navigateToChat(bob)
        nav.clearChatRouteIfMatching { it is ChatRoute.Direct && it.contact == alice }
        assertEquals(ChatRoute.Direct(bob), nav.chatsSelectedRoute.value)
        nav.clearChatRouteIfMatching { it is ChatRoute.Direct && it.contact == bob }
        assertEquals(ChatRoute.Direct(alice), nav.chatsSelectedRoute.value)
        assertEquals(listOf(NavKey.ChatDetail(ChatRoute.Direct(alice))), nav.backStackOf(AppTab.CHATS))
    }

    @Test
    fun `existing direct route survives an empty conversation snapshot`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val alice = ContactRef.ById(testUuid(13))
        nav.navigateToChat(alice)
        nav.reconcileSelectedChatRoute(null) { null }
        assertEquals(ChatRoute.Direct(alice), nav.chatsSelectedRoute.value)
    }

    @Test
    fun `new direct route closes when its contact is deleted`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val aliceId = Uuid.normalized("20000000-0000-4000-8000-000000000001")
        nav.navigateToNewChat(aliceId)

        nav.reconcileSelectedChatRoute(null) { null }
        assertEquals(ChatRoute.Direct(ContactRef.ById(aliceId)), nav.chatsSelectedRoute.value)

        nav.reconcileSelectedChatRoute(null) { it }
        nav.reconcileSelectedChatRoute(emptySet()) { null }
        assertNull(nav.chatsSelectedRoute.value)
    }

    @Test
    fun `direct retention distinguishes present missing and unknown contact ids`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            val aliceId = Uuid.normalized("20000000-0000-4000-8000-000000000002")
            nav.navigateToChat(aliceId)
            nav.reconcileSelectedChatRoute(setOf(aliceId)) { null }
            assertEquals(ChatRoute.Direct(ContactRef.ById(aliceId)), nav.chatsSelectedRoute.value)
            nav.reconcileSelectedChatRoute(null) { null }
            assertEquals(ChatRoute.Direct(ContactRef.ById(aliceId)), nav.chatsSelectedRoute.value)
            nav.reconcileSelectedChatRoute(emptySet()) { null }
            assertNull(nav.chatsSelectedRoute.value)
        }

    @Test
    fun `matched direct row wins over an empty contact set`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val aliceId = Uuid.normalized("20000000-0000-4000-8000-000000000003")
        nav.navigateToChat(aliceId)
        nav.reconcileSelectedChatRoute(emptySet()) { it }
        assertEquals(ChatRoute.Direct(ContactRef.ById(aliceId)), nav.chatsSelectedRoute.value)
    }

    @Test
    fun `unseen new direct closes when the contact is already missing`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val aliceId = Uuid.normalized("20000000-0000-4000-8000-000000000004")
        nav.navigateToNewChat(aliceId)
        nav.reconcileSelectedChatRoute(emptySet()) { null }
        assertNull(nav.chatsSelectedRoute.value)
    }

    @Test
    fun `missing room and channel routes pop immediately`() = runTest(UnconfinedTestDispatcher()) {
        val navRoom = coordinator(backgroundScope)
        navRoom.navigateToRoom("room")
        navRoom.reconcileSelectedChatRoute(null) { null }
        assertNull(navRoom.chatsSelectedRoute.value)

        val navChan = coordinator(backgroundScope)
        navChan.navigateToChannel(testUuid(14))
        navChan.reconcileSelectedChatRoute(null) { null }
        assertNull(navChan.chatsSelectedRoute.value)
    }

    @Test
    fun `chat to chat push keeps prior chat for Back`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val alice = ContactRef.ById(testUuid(15))
        val bob = ContactRef.ById(testUuid(16))
        nav.navigateToChat(alice)
        nav.navigateToChat(bob)
        assertEquals(
            listOf(
                NavKey.ChatDetail(ChatRoute.Direct(alice)),
                NavKey.ChatDetail(ChatRoute.Direct(bob)),
            ),
            nav.backStackOf(AppTab.CHATS),
        )
        assertEquals(ChatRoute.Direct(bob), nav.chatsSelectedRoute.value)
        assertTrue(nav.handleSystemBack())
        assertEquals(listOf(NavKey.ChatDetail(ChatRoute.Direct(alice))), nav.backStackOf(AppTab.CHATS))
        assertEquals(ChatRoute.Direct(alice), nav.chatsSelectedRoute.value)
        assertFalse(nav.tabBarVisible.value)
        assertTrue(nav.handleSystemBack())
        assertTrue(nav.backStackOf(AppTab.CHATS).isEmpty())
        assertNull(nav.chatsSelectedRoute.value)
        assertTrue(nav.tabBarVisible.value)
    }

    @Test
    fun `navigating to same chat does not deepen stack`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val alice = ContactRef.ById(testUuid(17))
        nav.navigateToChat(alice)
        nav.navigateToChat(alice)
        assertEquals(listOf(NavKey.ChatDetail(ChatRoute.Direct(alice))), nav.backStackOf(AppTab.CHATS))
    }

    @Test
    fun `chat stack respects max depth cap`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val depth = NavigationCoordinator.MAX_CHAT_BACK_STACK_DEPTH
        repeat(depth + 3) { i ->
            nav.navigateToChat(testUuid(100 + i))
        }
        val stack = nav.backStackOf(AppTab.CHATS)
        assertEquals(depth, stack.size)
        assertEquals(NavKey.ChatDetail(ChatRoute.Direct(ContactRef.ById(testUuid(100 + depth + 2)))), stack.last())
    }

    @Test
    fun `nodes sub-routes push onto Nodes stack, hide compact tab bar, and clear on Back`() =
        runTest(UnconfinedTestDispatcher()) {
            data class Case(
                val navigate: NavigationCoordinator.() -> Unit,
                val expectedKey: NavKey,
                val activeFlag: (NavigationCoordinator) -> Boolean,
            )
            val cases = listOf(
                Case(NavigationCoordinator::navigateToDiscovery, NavKey.Discovery) { it.nodesShowingDiscovery.value },
                Case(NavigationCoordinator::navigateToBlockedContacts, NavKey.BlockedContacts) {
                    it.nodesShowingBlocked.value
                },
                Case(NavigationCoordinator::navigateToWatchlist, NavKey.Watchlist) { it.nodesShowingWatchlist.value },
            )
            for (case in cases) {
                val nav = coordinator(backgroundScope)
                case.navigate(nav)
                assertEquals(AppTab.NODES, nav.selectedTab.value)
                assertTrue(case.activeFlag(nav))
                assertNull(nav.selectedContact.value)
                assertFalse(nav.tabBarVisible.value)
                assertEquals(listOf(case.expectedKey), nav.backStackOf(AppTab.NODES))
                assertTrue(nav.handleSystemBack())
                assertFalse(case.activeFlag(nav))
                assertTrue(nav.tabBarVisible.value)
                assertFalse(nav.canHandleSystemBack())
            }
        }

    @Test
    fun `navigateToContacts switches to the Nodes tab and drops an open contact`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            val contactA = testUuid(20)
            nav.navigateToChat(contactA)
            nav.navigateToContactDetail(testUuid(21))
            nav.navigateToContacts()
            assertEquals(AppTab.NODES, nav.selectedTab.value)
            assertNull(nav.selectedContact.value)
            assertTrue(nav.tabBarVisible.value)
            assertTrue(nav.backStackOf(AppTab.NODES).isEmpty())
            assertEquals("direct:id:${contactA.value}", nav.chatsSelectedRoute.value?.conversationId)
        }

    @Test
    fun `a direct notification opens that chat and leaves the nodes contact`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val stale = Uuid.normalized("B0000000-0000-0000-0000-0000000000B2")
        val contact = Uuid.normalized("a0000000-0000-0000-0000-0000000000a1")
        nav.navigateToContactDetail(stale)
        val pending = PendingConversationOpen<NotificationConversationOpen>()
        pending.markReady { nav.openDirectNotification(it) }
        val msgId = "30000000-0000-4000-8000-000000000001"
        pending.submit(
            NotificationConversationOpen(
                ConversationKey.direct(contact).value,
                messageId = msgId.lowercase(),
            ),
        )
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        val route = nav.chatsSelectedRoute.value
        assertIs<ChatRoute.Direct>(route)
        assertEquals(ContactRef.ById(contact), route.contact)
        assertEquals(ContactRef.ById(stale), nav.selectedContact.value)
        assertEquals(msgId, nav.pendingScrollTarget.value?.messageID?.value)
        assertFalse(nav.openDirectNotification(NotificationConversationOpen("not-a-conversation")))
        assertEquals(ContactRef.ById(contact), (nav.chatsSelectedRoute.value as ChatRoute.Direct).contact)
    }

    @Test
    fun `contact detail from blocked contacts keeps the list under the detail`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val blocked = ContactRef.ById(testUuid(22))
        nav.navigateToBlockedContacts()
        nav.navigateToContactDetail(blocked)
        assertEquals(
            listOf(NavKey.BlockedContacts, NavKey.ContactDetail(blocked)),
            nav.backStackOf(AppTab.NODES),
        )
        assertTrue(nav.nodesShowingBlocked.value)
        assertTrue(nav.handleSystemBack())
        assertTrue(nav.nodesShowingBlocked.value)
        assertEquals(listOf(NavKey.BlockedContacts), nav.backStackOf(AppTab.NODES))
    }

    @Test
    fun `contact detail from watchlist keeps the board under the detail`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val repeater = ContactRef.ById(testUuid(23))
        nav.navigateToWatchlist()
        nav.navigateToContactDetail(repeater)
        assertEquals(
            listOf(NavKey.Watchlist, NavKey.ContactDetail(repeater)),
            nav.backStackOf(AppTab.NODES),
        )
        assertTrue(nav.nodesShowingWatchlist.value)
        assertTrue(nav.handleSystemBack())
        assertTrue(nav.nodesShowingWatchlist.value)
        assertEquals(listOf(NavKey.Watchlist), nav.backStackOf(AppTab.NODES))
    }

    @Test
    fun `navigateToContactDetail sets the contact and Nodes tab, hides tab bar, and Back restores it`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            val contact1 = ContactRef.ById(testUuid(24))
            nav.navigateToChat(testUuid(25))
            assertFalse(nav.tabBarVisible.value)
            nav.navigateToContactDetail(contact1)
            assertEquals(AppTab.NODES, nav.selectedTab.value)
            assertEquals(contact1, nav.selectedContact.value)
            assertFalse(nav.nodesShowingDiscovery.value)
            assertFalse(nav.nodesShowingBlocked.value)
            assertFalse(nav.nodesShowingWatchlist.value)
            assertFalse(nav.tabBarVisible.value)
            assertTrue(nav.canHandleSystemBack())
            assertTrue(nav.handleSystemBack())
            assertTrue(nav.tabBarVisible.value)
        }

    @Test
    fun `navigateToContactDetailFromChat stays on Chats and Back returns to the thread`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            val contact1 = ContactRef.ById(testUuid(26))
            nav.navigateToChat(contact1)
            assertFalse(nav.tabBarVisible.value)
            assertEquals(AppTab.CHATS, nav.selectedTab.value)

            nav.navigateToContactDetailFromChat(contact1)
            assertEquals(AppTab.CHATS, nav.selectedTab.value)
            assertEquals(ChatRoute.Direct(contact1), nav.chatsSelectedRoute.value)
            assertNull(nav.selectedContact.value)
            assertFalse(nav.tabBarVisible.value)
            assertEquals(
                listOf(
                    NavKey.ChatDetail(ChatRoute.Direct(contact1)),
                    NavKey.ContactDetail(contact1, fromDirectChat = true),
                ),
                nav.backStackOf(AppTab.CHATS),
            )

            assertTrue(nav.handleSystemBack())
            assertEquals(AppTab.CHATS, nav.selectedTab.value)
            assertEquals(listOf(NavKey.ChatDetail(ChatRoute.Direct(contact1))), nav.backStackOf(AppTab.CHATS))
            assertEquals(ChatRoute.Direct(contact1), nav.chatsSelectedRoute.value)
            assertFalse(nav.tabBarVisible.value)
        }

    @Test
    fun `opening a chat while contact info is showing drops the overlay`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        val contact1 = ContactRef.ById(testUuid(27))
        val contact2 = ContactRef.ById(testUuid(28))
        nav.navigateToChat(contact1)
        nav.navigateToContactDetailFromChat(contact1)
        nav.navigateToChat(contact2)
        assertEquals(
            listOf(
                NavKey.ChatDetail(ChatRoute.Direct(contact1)),
                NavKey.ChatDetail(ChatRoute.Direct(contact2)),
            ),
            nav.backStackOf(AppTab.CHATS),
        )
        assertEquals(ChatRoute.Direct(contact2), nav.chatsSelectedRoute.value)
    }

    @Test
    fun `navigateToMap restores tab bar, pushes MapFocus, and Back returns to chat`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            val chat1 = ContactRef.ById(testUuid(29))
            nav.navigateToChat(chat1)
            assertFalse(nav.tabBarVisible.value)
            assertEquals(AppTab.CHATS, nav.selectedTab.value)

            nav.navigateToMap(1.5, -2.5)
            assertEquals(AppTab.MAP, nav.selectedTab.value)
            assertEquals(MapFocusRequest(1.5, -2.5), nav.pendingMapFocus.value)
            assertTrue(nav.tabBarVisible.value)
            assertEquals(listOf(NavKey.MapFocus), nav.backStackOf(AppTab.MAP))
            assertTrue(nav.canHandleSystemBack())
            assertEquals(listOf(NavKey.ChatDetail(ChatRoute.Direct(chat1))), nav.backStackOf(AppTab.CHATS))

            assertTrue(nav.handleSystemBack())
            assertEquals(AppTab.CHATS, nav.selectedTab.value)
            assertEquals(ChatRoute.Direct(chat1), nav.chatsSelectedRoute.value)
            assertFalse(nav.tabBarVisible.value)
            assertNull(nav.pendingMapFocus.value)
            assertEquals(MapFocusRequest(1.5, -2.5), nav.droppedMapPin.value)
            assertFalse(nav.canPop(AppTab.MAP))

            nav.clearDroppedMapPin()
            assertNull(nav.droppedMapPin.value)
        }

    @Test
    fun `navigateToMap from root selects map with focus and consumable Back`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        nav.navigateToMap(1.0, 2.0)
        assertEquals(AppTab.MAP, nav.selectedTab.value)
        assertEquals(MapFocusRequest(1.0, 2.0), nav.pendingMapFocus.value)
        assertTrue(nav.tabBarVisible.value)
        assertTrue(nav.canHandleSystemBack())
        nav.clearPendingMapFocus()
        assertNull(nav.pendingMapFocus.value)
        assertEquals(MapFocusRequest(1.0, 2.0), nav.droppedMapPin.value)
        assertTrue(nav.handleSystemBack())
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
    }

    @Test
    fun `contact and channel links stage onto modalStack and remove independently`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            val contact = MeshCoreDeepLink.Contact("N", ByteArray(32), one.meshcore.model.ContactType.CHAT)
            val channel = MeshCoreDeepLink.Channel("C", ByteArray(16))
            nav.stageContactLink(contact)
            nav.stageChannelLink(channel)
            assertEquals(
                listOf(ShellSheetRoute.ConfirmAddContact(contact), ShellSheetRoute.JoinChannelLink(channel)),
                nav.modalStack.value,
            )
            nav.removeModal { it is ShellSheetRoute.ConfirmAddContact }
            assertEquals(listOf(ShellSheetRoute.JoinChannelLink(channel)), nav.modalStack.value)
            nav.removeModal { it is ShellSheetRoute.JoinChannelLink }
            assertTrue(nav.modalStack.value.isEmpty())
        }

    @Test
    fun `dismissing staged deep-link confirmations isolates unrelated staged state without radio`() =
        runTest(UnconfinedTestDispatcher()) {
            val contact = MeshCoreDeepLink.Contact("N", ByteArray(32), one.meshcore.model.ContactType.CHAT)
            val channel = MeshCoreDeepLink.Channel("C", ByteArray(16))
            val request = MeshCoreDeepLink.SendMessage(
                kind = MeshCoreDeepLink.SendMessage.Kind.CONTACT,
                targetId = "contact-1",
                text = "hello",
            )
            val advert = MeshCoreDeepLink.SendAdvert(flood = false)

            with(coordinator(backgroundScope)) {
                stageContactLink(contact)
                stageSendMessage(request)
                assertEquals(
                    listOf(ShellSheetRoute.ConfirmAddContact(contact), ShellDialogRoute.SendMessageConfirm(request)),
                    modalStack.value,
                )
                consumeSendMessage()
                assertEquals(listOf(ShellSheetRoute.ConfirmAddContact(contact)), modalStack.value)
                assertEquals(0, radioSheetEpoch.value)
            }
            with(coordinator(backgroundScope)) {
                stageHashtagLink("#pond")
                stageSendMessage(request)
                removeModal { it is ShellSheetRoute.JoinHashtagFromMessage }
                assertEquals(listOf(ShellDialogRoute.SendMessageConfirm(request)), modalStack.value)
                assertEquals(0, radioSheetEpoch.value)
            }
            with(coordinator(backgroundScope)) {
                stageContactLink(contact)
                stageChannelLink(channel)
                stageSendMessage(request)
                removeModal { it is ShellSheetRoute.ConfirmAddContact }
                assertEquals(
                    listOf(ShellSheetRoute.JoinChannelLink(channel), ShellDialogRoute.SendMessageConfirm(request)),
                    modalStack.value,
                )
                assertEquals(0, radioSheetEpoch.value)
            }
            with(coordinator(backgroundScope)) {
                stageSendAdvert(advert)
                stageSendMessage(request)
                consumeSendAdvert()
                assertEquals(listOf(ShellDialogRoute.SendMessageConfirm(request)), modalStack.value)
                assertEquals(0, radioSheetEpoch.value)
            }
            with(coordinator(backgroundScope)) {
                stageContactLink(contact)
                stageChannelLink(channel)
                removeModal { it is ShellSheetRoute.JoinChannelLink }
                assertEquals(listOf(ShellSheetRoute.ConfirmAddContact(contact)), modalStack.value)
                assertEquals(0, radioSheetEpoch.value)
            }
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NavigationCoordinatorShellTest {

    @Test
    fun `clearPendingLinks clears deep-link confirmations and every per-radio field`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            nav.stageContactLink(
                MeshCoreDeepLink.Contact("N", ByteArray(32), one.meshcore.model.ContactType.CHAT),
            )
            nav.navigateToContactDetail(testUuid(30))
            nav.navigateToDiscovery()
            nav.navigateToChat(testUuid(31))

            nav.clearPendingLinks()

            assertTrue(nav.modalStack.value.isEmpty())
            assertNull(nav.selectedContact.value)
            assertFalse(nav.nodesShowingDiscovery.value)
            assertNull(nav.chatsSelectedRoute.value)
            assertEquals(1, nav.radioSheetEpoch.value)
        }

    @Test
    fun `clearPerRadioSelection clears radio-bound state while keeping offline tools and app settings`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            assertEquals(0, nav.radioSheetEpoch.value)
            nav.clearPerRadioSelection()
            assertEquals(1, nav.radioSheetEpoch.value)
            nav.clearPerDeviceSelection()
            assertEquals(1, nav.radioSheetEpoch.value)

            nav.navigateToChat(testUuid(32))
            for (tool in listOf(ToolSelection.CLI, ToolSelection.RX_LOG, ToolSelection.TRACE_PATH)) {
                assertTrue(tool.requiresRadio, tool.name)
                nav.selectTool(tool)
                nav.clearPerRadioSelection()
                assertNull(nav.selectedTool.value, tool.name)
            }
            assertNull(nav.chatsSelectedRoute.value)

            nav.selectTool(ToolSelection.LINE_OF_SIGHT)
            nav.clearPerRadioSelection()
            assertEquals(ToolSelection.LINE_OF_SIGHT, nav.selectedTool.value)

            nav.selectSetting(SettingsDestination.Device.DeviceInfo)
            nav.clearPerDeviceSelection()
            assertNull(nav.selectedSetting.value)

            nav.selectSetting(SettingsDestination.App.Backup)
            nav.clearPerDeviceSelection()
            assertEquals(SettingsDestination.App.Backup, nav.selectedSetting.value)
        }

    @Test
    fun localSelectionAndEmptyClearOperationsPreserveUnrelatedPrefs() = runTest(UnconfinedTestDispatcher()) {
        val prefs = InMemoryPreferencesStore()
        val nav = coordinator(backgroundScope, prefs)
        val before = prefs.snapshot()

        assertFalse(nav.consumePendingScrollRequest(one.meshcore.model.Uuid.random()))
        nav.clearPendingMapFocus()
        nav.clearDroppedMapPin()
        nav.removeModal { it is ShellSheetRoute.ConfirmAddContact }
        nav.removeModal { it is ShellSheetRoute.JoinChannelLink }
        nav.setSidebarWide(false)
        assertEquals(before, prefs.snapshot())

        nav.setSidebarWide(true)
        assertTrue(nav.isSidebarTiled.value)
        nav.selectSetting(SettingsDestination.App.Backup)
        assertEquals(SettingsDestination.App.Backup, nav.selectedSetting.value)
        assertEquals(
            before - NavigationCoordinator.NAVIGATION_STATE_KEY,
            prefs.snapshot() - NavigationCoordinator.NAVIGATION_STATE_KEY,
        )
    }

    @Test
    fun `isSidebarTiled tracks container width and collapsing tools`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        nav.setSidebarWide(true)
        nav.selectTab(AppTab.NODES)
        assertTrue(nav.isSidebarTiled.value)

        nav.setSidebarWide(false)
        nav.selectTab(AppTab.NODES)
        assertFalse(nav.isSidebarTiled.value)
        nav.selectTab(AppTab.MAP)
        assertFalse(nav.isSidebarTiled.value)

        nav.setSidebarWide(true)
        nav.selectTab(AppTab.TOOLS)
        assertTrue(nav.isSidebarTiled.value)
        nav.selectTool(ToolSelection.LINE_OF_SIGHT)
        assertFalse(nav.isSidebarTiled.value)
        nav.selectTool(ToolSelection.RX_LOG)
        assertTrue(nav.isSidebarTiled.value)
    }

    @Test
    fun `push and pop maintain a per-tab back stack`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        assertFalse(nav.canPop(AppTab.NODES))
        nav.push(AppTab.NODES, NavKey.ContactDetail(ContactRef.ById(testUuid(33))))
        assertTrue(nav.canPop(AppTab.NODES))
        assertFalse(nav.canPop(AppTab.CHATS))
        assertTrue(nav.pop(AppTab.NODES))
        assertFalse(nav.canPop(AppTab.NODES))
        assertNull(nav.selectedContact.value)
        assertFalse(nav.pop(AppTab.NODES))
    }

    @Test
    fun `popToRoot clears stack and tab-local tool or setting`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        nav.navigateToChat(testUuid(34))
        nav.popToRoot(AppTab.CHATS)
        assertNull(nav.chatsSelectedRoute.value)
        assertTrue(nav.tabBarVisible.value)
        assertFalse(nav.canPop(AppTab.CHATS))

        nav.selectTab(AppTab.TOOLS)
        nav.selectTool(ToolSelection.RX_LOG)
        nav.popToRoot(AppTab.TOOLS)
        assertNull(nav.selectedTool.value)

        nav.selectTab(AppTab.SETTINGS)
        nav.selectSetting(SettingsDestination.Preferences.Appearance)
        nav.popToRoot(AppTab.SETTINGS)
        assertNull(nav.selectedSetting.value)
    }

    @Test
    fun `handleSystemBack pops tool then stack then yields at root`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        assertFalse(nav.canHandleSystemBack())
        assertFalse(nav.handleSystemBack())

        nav.selectTab(AppTab.TOOLS)
        nav.selectTool(ToolSelection.LINE_OF_SIGHT)
        assertTrue(nav.canHandleSystemBack())
        assertTrue(nav.handleSystemBack())
        assertNull(nav.selectedTool.value)
        assertFalse(nav.canHandleSystemBack())

        nav.navigateToChat(testUuid(35))
        assertTrue(nav.handleSystemBack())
        assertNull(nav.chatsSelectedRoute.value)
        assertFalse(nav.canHandleSystemBack())
    }

    @Test
    fun `handleSystemBack pops nested and root settings destinations`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        nav.selectTab(AppTab.SETTINGS)
        nav.selectSetting(SettingsDestination.App.Backup)
        assertTrue(nav.handleSystemBack())
        assertNull(nav.selectedSetting.value)

        nav.selectSetting(SettingsDestination.Device.RegionManagement)
        assertTrue(nav.handleSystemBack())
        assertEquals(SettingsDestination.Device.Advanced, nav.selectedSetting.value)
        assertTrue(nav.handleSystemBack())
        assertNull(nav.selectedSetting.value)

        nav.selectSetting(SettingsDestination.Device.PublicKey)
        assertEquals(
            listOf(
                NavKey.SettingDetail(SettingsDestination.Device.DeviceInfo),
                NavKey.SettingDetail(SettingsDestination.Device.PublicKey),
            ),
            nav.backStackOf(AppTab.SETTINGS),
        )
        assertTrue(nav.handleSystemBack())
        assertEquals(SettingsDestination.Device.DeviceInfo, nav.selectedSetting.value)
    }

    @Test
    fun `clearPerDeviceSelection prunes Advanced beneath ConfigImport`() = runTest(UnconfinedTestDispatcher()) {
        val nav = coordinator(backgroundScope)
        nav.selectTab(AppTab.SETTINGS)
        nav.selectSetting(SettingsDestination.Device.ConfigImport, isDeviceConnected = true)
        assertEquals(
            listOf(
                NavKey.SettingDetail(SettingsDestination.Device.Advanced),
                NavKey.SettingDetail(SettingsDestination.Device.ConfigImport),
            ),
            nav.backStackOf(AppTab.SETTINGS),
        )

        nav.clearPerDeviceSelection()
        assertEquals(SettingsDestination.Device.ConfigImport, nav.selectedSetting.value)
        assertEquals(
            listOf(NavKey.SettingDetail(SettingsDestination.Device.ConfigImport)),
            nav.backStackOf(AppTab.SETTINGS),
        )
        assertTrue(nav.handleSystemBack(isDeviceConnected = false))
        assertNull(nav.selectedSetting.value)
    }

    @Test
    fun `selecting a tab persists its index`() = runTest(UnconfinedTestDispatcher()) {
        val prefs = InMemoryPreferencesStore()
        val nav = coordinator(backgroundScope, prefs)
        nav.selectTab(AppTab.MAP)
        assertEquals(AppTab.MAP.index, prefs.getInt(NavigationCoordinator.SELECTED_TAB_KEY))
    }

    @Test
    fun `a tab persist fault does not stop later tab writes`() = runTest(UnconfinedTestDispatcher()) {
        val backing = InMemoryPreferencesStore()
        var writes = 0
        val prefs = object : PreferencesStore by backing {
            override suspend fun putInt(key: String, value: Int) {
                writes += 1
                if (writes == 1) error("datastore down")
                backing.putInt(key, value)
            }
        }
        val nav = coordinator(backgroundScope, prefs)
        nav.selectTab(AppTab.MAP)
        assertEquals(AppTab.MAP.index, backing.getInt(NavigationCoordinator.SELECTED_TAB_KEY))
    }

    @Test
    fun `a persisted tab index is restored on construction`() = runTest(UnconfinedTestDispatcher()) {
        val prefs = InMemoryPreferencesStore(mapOf(NavigationCoordinator.SELECTED_TAB_KEY to AppTab.TOOLS.index))
        val nav = coordinator(backgroundScope, prefs)
        assertEquals(AppTab.TOOLS, nav.selectedTab.value)
    }

    @Test
    fun `a tab restore fault still persists later writes`() = runTest(UnconfinedTestDispatcher()) {
        val backing = InMemoryPreferencesStore(mapOf(NavigationCoordinator.SELECTED_TAB_KEY to AppTab.TOOLS.index))
        val prefs = object : PreferencesStore by backing {
            override suspend fun getInt(key: String): Int? {
                if (key == NavigationCoordinator.SELECTED_TAB_KEY) error("datastore down")
                return backing.getInt(key)
            }
        }
        val nav = coordinator(backgroundScope, prefs)
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        nav.selectTab(AppTab.MAP)
        assertEquals(AppTab.MAP.index, backing.getInt(NavigationCoordinator.SELECTED_TAB_KEY))
    }

    @Test
    fun `a cancelled tab restore does not persist later writes`() = runTest(UnconfinedTestDispatcher()) {
        val backing = InMemoryPreferencesStore()
        val prefs = object : PreferencesStore by backing {
            override suspend fun getInt(key: String): Int? {
                if (key == NavigationCoordinator.SELECTED_TAB_KEY) throw CancellationException("stopped")
                return backing.getInt(key)
            }
        }
        val nav = coordinator(backgroundScope, prefs)
        nav.selectTab(AppTab.MAP)
        assertNull(backing.getInt(NavigationCoordinator.SELECTED_TAB_KEY))
        assertEquals(AppTab.MAP, nav.selectedTab.value)
    }

    @Test
    fun `a cancelled tab write stops later writes`() = runTest(UnconfinedTestDispatcher()) {
        val backing = InMemoryPreferencesStore()
        var writes = 0
        val prefs = object : PreferencesStore by backing {
            override suspend fun putInt(key: String, value: Int) {
                writes += 1
                if (writes == 1) throw CancellationException("stopped")
                backing.putInt(key, value)
            }
        }
        val nav = coordinator(backgroundScope, prefs)
        nav.selectTab(AppTab.MAP)
        assertEquals(1, writes)
        assertNull(backing.getInt(NavigationCoordinator.SELECTED_TAB_KEY))
        assertEquals(AppTab.MAP, nav.selectedTab.value)
    }

    @Test
    fun `derived StateFlow values update synchronously without advancing StandardTestDispatcher`() =
        runTest(StandardTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            nav.setSidebarWide(true)
            nav.selectTool(ToolSelection.RX_LOG)
            nav.selectTab(AppTab.TOOLS)
            assertTrue(nav.isSidebarTiled.value)
            assertEquals(ToolSelection.RX_LOG, nav.selectedTool.value)

            nav.selectTool(ToolSelection.LINE_OF_SIGHT)
            assertFalse(nav.isSidebarTiled.value)

            nav.navigateToBlockedContacts()
            assertTrue(nav.nodesShowingBlocked.value)
            val node1 = ContactRef.ById(testUuid(36))
            nav.navigateToContactDetail(node1)
            assertEquals(node1, nav.selectedContact.value)

            nav.selectSetting(SettingsDestination.Preferences.Appearance)
            assertEquals(SettingsDestination.Preferences.Appearance, nav.selectedSetting.value)

            val peer1 = ContactRef.ById(testUuid(37))
            nav.navigateToChat(peer1)
            assertEquals(ChatRoute.Direct(peer1), nav.chatsSelectedRoute.value)
            assertFalse(nav.tabBarVisible.value)
        }

    @Test
    fun `pushed tool and setting destinations hide compact tab bar and restore on pop or root switch`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = coordinator(backgroundScope)
            nav.selectTab(AppTab.TOOLS)
            assertTrue(nav.tabBarVisible.value)
            for (tool in listOf(ToolSelection.RX_LOG, ToolSelection.CLI, ToolSelection.LINE_OF_SIGHT)) {
                nav.selectTool(tool)
                assertFalse(nav.tabBarVisible.value)
            }
            nav.selectTab(AppTab.CHATS)
            assertTrue(nav.tabBarVisible.value)
            nav.selectTab(AppTab.TOOLS)
            assertFalse(nav.tabBarVisible.value)
            assertTrue(nav.pop(AppTab.TOOLS))
            assertTrue(nav.tabBarVisible.value)

            nav.selectTab(AppTab.SETTINGS)
            nav.selectSetting(SettingsDestination.Preferences.Appearance)
            assertFalse(nav.tabBarVisible.value)
            assertTrue(nav.handleSystemBack())
            assertTrue(nav.tabBarVisible.value)
        }
}

private fun coordinator(scope: CoroutineScope, prefs: PreferencesStore? = null) = NavigationCoordinator(scope, prefs)

private fun testUuid(index: Int): Uuid = Uuid.normalized(
    "40000000-0000-4000-8000-%012x".format(index),
)
