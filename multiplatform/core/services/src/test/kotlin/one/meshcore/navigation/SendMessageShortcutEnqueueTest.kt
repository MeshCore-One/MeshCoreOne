package one.meshcore.navigation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ChannelDto
import one.meshcore.connection.RadioConnectionState
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.testing.testContactDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NavigationNodeRemovalTest {
    @Test
    fun matchingRemovalClearsDetailWhilePreservingBlockedContacts() = runTest {
        val navigation = NavigationCoordinator(backgroundScope)
        navigation.navigateToBlockedContacts()
        navigation.navigateToContactDetail(CONTACT)
        navigation.clearSelectedContactIfMatching(Uuid.normalized(CONTACT.value.lowercase()))
        assertNull(navigation.selectedContact.value)
        assertEquals(listOf(NavKey.BlockedContacts), navigation.backStackOf(AppTab.NODES))
        assertFalse(navigation.nodesShowingDiscovery.value)
        assertTrue(navigation.nodesShowingBlocked.value)
        assertEquals(AppTab.NODES, navigation.selectedTab.value)
    }

    @Test
    fun matchingRemovalClearsWatchlistDetailAndHistoryWhilePreservingWatchlist() = runTest {
        val navigation = NavigationCoordinator(backgroundScope)
        navigation.navigateToWatchlist()
        navigation.navigateToContactDetail(CONTACT)
        navigation.showSavedHistory(CONTACT)
        navigation.clearSelectedContactIfMatching(Uuid.normalized(CONTACT.value.lowercase()))
        assertNull(navigation.selectedContact.value)
        assertEquals(listOf(NavKey.Watchlist), navigation.backStackOf(AppTab.NODES))
        assertTrue(navigation.nodesShowingWatchlist.value)
    }

    @Test
    fun matchingRemovalClearsChatContactDetailAndHistoryWithoutTouchingThread() = runTest {
        val navigation = NavigationCoordinator(backgroundScope)
        navigation.navigateToChat(CONTACT)
        navigation.navigateToContactDetailFromChat(CONTACT)
        navigation.showSavedHistory(CONTACT)
        assertNull(navigation.selectedContact.value)

        navigation.clearSelectedContactIfMatching(Uuid.normalized(CONTACT.value.lowercase()))

        assertNull(navigation.selectedContact.value)
        assertEquals(
            listOf(NavKey.ChatDetail(ChatRoute.Direct(CONTACT_REF))),
            navigation.backStackOf(AppTab.CHATS),
        )
        assertEquals(ChatRoute.Direct(CONTACT_REF), navigation.chatsSelectedRoute.value)
        assertFalse(navigation.tabBarVisible.value)
    }

    @Test
    fun navigatingToSecondContactFromWatchlistReplacesTopContactDetail() = runTest {
        val navigation = NavigationCoordinator(backgroundScope)
        navigation.navigateToWatchlist()
        navigation.navigateToContactDetail(CONTACT)
        navigation.navigateToContactDetail(SECOND_CONTACT)

        assertEquals(SECOND_CONTACT_REF, navigation.selectedContact.value)
        assertEquals(
            listOf(NavKey.Watchlist, NavKey.ContactDetail(SECOND_CONTACT_REF)),
            navigation.backStackOf(AppTab.NODES),
        )
    }

    @Test
    fun anUnrelatedRemovalPreservesTheSelectedNodeAndStack() = runTest {
        val navigation = NavigationCoordinator(backgroundScope)
        navigation.navigateToContactDetail(CONTACT)
        val stack = navigation.backStackOf(AppTab.NODES)
        navigation.clearSelectedContactIfMatching(OTHER_CONTACT)
        assertEquals(CONTACT_REF, navigation.selectedContact.value)
        assertEquals(stack, navigation.backStackOf(AppTab.NODES))
    }

    @Test
    fun inactiveNodesCleanupPreservesChatsAndPendingRequests() = runTest {
        val navigation = NavigationCoordinator(backgroundScope)
        navigation.navigateToContactDetail(CONTACT)
        navigation.navigateToChat(
            OTHER_CONTACT,
            scrollToMessageId = Uuid.normalized("10000000-0000-4000-8000-000000000099"),
        )
        val request = navigation.pendingScrollTarget.value
        val chats = navigation.backStackOf(AppTab.CHATS)
        val route = navigation.chatsSelectedRoute.value
        navigation.clearSelectedContactIfMatching(CONTACT)
        assertNull(navigation.selectedContact.value)
        assertTrue(navigation.backStackOf(AppTab.NODES).isEmpty())
        assertEquals(AppTab.CHATS, navigation.selectedTab.value)
        assertEquals(chats, navigation.backStackOf(AppTab.CHATS))
        assertEquals(route, navigation.chatsSelectedRoute.value)
        assertSame(request, navigation.pendingScrollTarget.value)
        assertFalse(navigation.tabBarVisible.value)
    }

    @Test
    fun noSelectedNodeLeavesDiscoveryAndItsBackPathUntouched() = runTest {
        val navigation = NavigationCoordinator(backgroundScope)
        navigation.navigateToDiscovery()
        navigation.clearSelectedContactIfMatching(CONTACT)
        assertTrue(navigation.nodesShowingDiscovery.value)
        assertEquals(listOf(NavKey.Discovery), navigation.backStackOf(AppTab.NODES))
    }

    private companion object {
        val CONTACT = Uuid.normalized("ABC00000-0000-0000-0000-000000000001")
        val CONTACT_REF = ContactRef.ById(CONTACT)
        val SECOND_CONTACT = Uuid.normalized("ABC00000-0000-0000-0000-000000000002")
        val SECOND_CONTACT_REF = ContactRef.ById(SECOND_CONTACT)
        val OTHER_CONTACT = Uuid.normalized("ABC00000-0000-0000-0000-000000000003")
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NavigationPersistenceTest {
    private val radioA = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val radioB = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
    private val contactUuid = Uuid.normalized("11111111-1111-1111-1111-111111111111")
    private val channelUuid = Uuid.normalized("22222222-2222-2222-2222-222222222222")
    private val contactId = contactUuid.value
    private val channelId = channelUuid.value
    private val contactRef = ContactRef.ById(contactUuid)
    private val channelRef = ChannelRef.ById(channelUuid)
    private val roomSessionId = "33333333-3333-3333-3333-333333333333"

    @Test
    fun `persisted navigation snapshot encodes strictly scalar IDs and omits DTOs or secrets`() {
        val state = PersistedNavigationState(
            radioId = radioA.value,
            selectedTab = AppTab.CHATS.index,
            chats = listOf(
                NavKey.ChatDetail(ChatRoute.Direct(contactRef)),
                NavKey.ChatDetail(ChatRoute.Channel(channelRef)),
                NavKey.ChatDetail(ChatRoute.Room(roomSessionId)),
            ),
            nodes = listOf(
                NavKey.Discovery,
                NavKey.ContactDetail(contactRef, fromDirectChat = false),
            ),
            selectedTool = ToolSelection.LINE_OF_SIGHT,
            selectedSetting = SettingsDestination.Preferences.Appearance,
            modals = listOf(
                PersistedModalRoute.ShareMyContact,
                PersistedModalRoute.ConnectRadio,
                PersistedModalRoute.Overlay(ShellOverlayRoute.ChannelInfo(channelRef)),
            ),
        )

        val encoded = encodePersistedNavigationState(state)

        assertTrue(contactId in encoded)
        assertTrue(channelId in encoded)
        assertTrue(roomSessionId in encoded)
        assertFalse("secret" in encoded)
        assertFalse("publicKey" in encoded)
        assertEquals(state, decodePersistedNavigationState(encoded))
    }

    @Test
    fun `ephemeral modal payloads and channel secrets never serialize into navigation state json`() =
        runTest(UnconfinedTestDispatcher()) {
            val prefs = InMemoryPreferencesStore()
            val coordinator = NavigationCoordinator(backgroundScope, prefs)
            coordinator.restoreNavigationState(activeRadioId = radioA, isConnected = true)
            coordinator.navigateToChannel(ChannelRef.bySecret(ByteArray(16) { 0x5A }))
            coordinator.pushModal(ShellOverlayRoute.ChannelInfo(ChannelRef.bySecret(ByteArray(16) { 0x5A })))
            coordinator.pushModal(
                ShellSheetRoute.JoinChannelLink(
                    MeshCoreDeepLink.Channel(name = "SecretOps", secret = ByteArray(16) { 0x5A }),
                ),
            )
            coordinator.pushModal(ShellSheetRoute.ShareTextPicker("UNBOUNDED_SHARE_PAYLOAD"))
            coordinator.pushModal(
                ShellSheetRoute.ConfirmAddContact(
                    MeshCoreDeepLink.Contact(
                        name = "Stranger",
                        publicKey = ByteArray(32) { 0x42 },
                        type = ContactType.CHAT,
                    ),
                ),
            )
            coordinator.pushModal(ShellSheetRoute.ShareContact(testContactDto(id = contactUuid)))
            coordinator.pushModal(
                ShellSheetRoute.MentionPicker(
                    name = "Alice",
                    matches = emptyList(),
                    isSelfMention = false,
                ),
            )
            coordinator.pushModal(ShellSheetRoute.ConnectRadio)
            coordinator.pushModal(ShellSheetRoute.ShareMyContact)
            coordinator.pushModal(ShellSheetRoute.JoinHashtagFromMessage("ops"))
            coordinator.pushModal(ShellOverlayRoute.ChannelInfo(channelRef))
            coordinator.pushModal(ShellOverlayRoute.SavedPathDetail("path-1"))
            coordinator.pushModal(ShellOverlayRoute.ContactMap(contactId))

            val savedJson = coordinator.navigationStateJsonFlow().first()
            assertFalse("SecretOps" in savedJson)
            assertFalse("5A5A5A" in savedJson)
            assertFalse("UNBOUNDED_SHARE_PAYLOAD" in savedJson)
            assertFalse("Stranger" in savedJson)

            val sameRadio = NavigationCoordinator(backgroundScope, prefs)
            sameRadio.seedSavedNavigationJson(savedJson)
            sameRadio.restoreNavigationState(activeRadioId = radioA, isConnected = true)
            assertNull(sameRadio.chatsSelectedRoute.value)
            assertEquals(
                listOf(
                    ShellSheetRoute.ConnectRadio,
                    ShellSheetRoute.ShareMyContact,
                    ShellSheetRoute.JoinHashtagFromMessage("ops"),
                    ShellOverlayRoute.ChannelInfo(channelRef),
                    ShellOverlayRoute.SavedPathDetail("path-1"),
                    ShellOverlayRoute.ContactMap(contactId),
                ),
                sameRadio.modalStack.value,
            )

            val switchedRadio = NavigationCoordinator(backgroundScope, prefs)
            switchedRadio.seedSavedNavigationJson(savedJson)
            switchedRadio.restoreNavigationState(activeRadioId = radioB, isConnected = true)
            assertEquals(listOf(ShellSheetRoute.ConnectRadio), switchedRadio.modalStack.value)
        }

    @Test
    fun `restoreConnectedSameRadioStillRedirectsRoomSessionToRoomAuth`() = runTest(UnconfinedTestDispatcher()) {
        val prefs = InMemoryPreferencesStore()
        val seed = NavigationCoordinator(backgroundScope, prefs)
        seed.restoreNavigationState(activeRadioId = radioA, isConnected = true)
        seed.navigateToRoom(roomSessionId, isConnected = true)
        seed.selectTool(ToolSelection.RX_LOG)
        seed.selectSetting(SettingsDestination.Device.DeviceInfo)
        val savedJson = seed.navigationStateJsonFlow().first()
        assertNull(prefs.getString(NavigationCoordinator.NAVIGATION_STATE_KEY))

        val restored = NavigationCoordinator(backgroundScope, prefs)
        restored.seedSavedNavigationJson(savedJson)
        restored.restoreNavigationState(activeRadioId = radioA, isConnected = true)

        assertEquals(AppTab.CHATS, restored.selectedTab.value)
        assertNull(restored.chatsSelectedRoute.value)
        assertTrue(restored.backStackOf(AppTab.CHATS).isEmpty())
        assertEquals(listOf(ShellOverlayRoute.RoomAuth(roomSessionId)), restored.modalStack.value)
        assertEquals(ToolSelection.RX_LOG, restored.selectedTool.value)
        assertEquals(SettingsDestination.Device.DeviceInfo, restored.selectedSetting.value)
    }

    @Test
    fun `restoreDisconnectedPreservesRoomRouteAndPrunesDeviceSettingsRadioToolsAndRoomAuth`() =
        runTest(UnconfinedTestDispatcher()) {
            val prefs = InMemoryPreferencesStore()
            val seed = NavigationCoordinator(backgroundScope, prefs)
            seed.restoreNavigationState(activeRadioId = radioA, isConnected = true)
            seed.navigateToRoom(roomSessionId, isConnected = true)
            seed.selectTool(ToolSelection.RX_LOG)
            seed.selectSetting(SettingsDestination.Device.DeviceInfo)
            val savedJson = seed.navigationStateJsonFlow().first()

            val restoredDisconnected = NavigationCoordinator(backgroundScope, prefs)
            restoredDisconnected.seedSavedNavigationJson(savedJson)
            restoredDisconnected.restoreNavigationState(activeRadioId = radioA, isConnected = false)

            val expectedRoom = ChatRoute.Room(roomSessionId, isConnected = false)
            assertEquals(AppTab.CHATS, restoredDisconnected.selectedTab.value)
            assertEquals(expectedRoom, restoredDisconnected.chatsSelectedRoute.value)
            assertEquals(listOf(NavKey.ChatDetail(expectedRoom)), restoredDisconnected.backStackOf(AppTab.CHATS))
            assertTrue(restoredDisconnected.modalStack.value.isEmpty())
            assertNull(restoredDisconnected.selectedTool.value)
            assertNull(restoredDisconnected.selectedSetting.value)

            val switchedRadio = NavigationCoordinator(backgroundScope, prefs)
            switchedRadio.seedSavedNavigationJson(savedJson)
            switchedRadio.restoreNavigationState(activeRadioId = radioB, isConnected = false)
            assertNull(switchedRadio.chatsSelectedRoute.value)
            assertTrue(switchedRadio.backStackOf(AppTab.CHATS).isEmpty())
        }

    @Test
    fun `restore preserves offline Line of Sight and direct or channel stacks for the same radio`() =
        runTest(UnconfinedTestDispatcher()) {
            val prefs = InMemoryPreferencesStore()
            val seed = NavigationCoordinator(backgroundScope, prefs)
            seed.restoreNavigationState(activeRadioId = radioA, isConnected = true)
            seed.navigateToChat(contactUuid)
            seed.navigateToContactDetail(contactUuid)
            seed.selectTool(ToolSelection.LINE_OF_SIGHT)
            seed.selectTab(AppTab.CHATS)
            val savedJson = seed.navigationStateJsonFlow().first()

            val restored = NavigationCoordinator(backgroundScope, prefs)
            restored.seedSavedNavigationJson(savedJson)
            restored.restoreNavigationState(activeRadioId = radioA, isConnected = false)

            assertEquals(ChatRoute.Direct(contactRef), restored.chatsSelectedRoute.value)
            assertEquals(contactRef, restored.selectedContact.value)
            assertEquals(ToolSelection.LINE_OF_SIGHT, restored.selectedTool.value)

            val freshLaunch = NavigationCoordinator(backgroundScope, prefs)
            freshLaunch.restoreNavigationState(activeRadioId = radioA, isConnected = false)
            assertNull(freshLaunch.chatsSelectedRoute.value)
            assertTrue(freshLaunch.backStackOf(AppTab.CHATS).isEmpty())
            assertTrue(freshLaunch.backStackOf(AppTab.NODES).isEmpty())
        }

    @Test
    fun `switching active radio prunes prior radio chats and nodes while preserving non-radio tools`() =
        runTest(UnconfinedTestDispatcher()) {
            val coordinator = NavigationCoordinator(backgroundScope, InMemoryPreferencesStore())
            coordinator.setActiveRadioId(radioA)
            coordinator.navigateToChat(contactUuid)
            coordinator.navigateToContactDetail(contactUuid)
            coordinator.selectTool(ToolSelection.RX_LOG)
            coordinator.selectSetting(SettingsDestination.Device.DeviceInfo)
            val epochBefore = coordinator.radioSheetEpoch.value

            coordinator.setActiveRadioId(radioB)

            assertNull(coordinator.chatsSelectedRoute.value)
            assertNull(coordinator.selectedContact.value)
            assertNull(coordinator.selectedTool.value)
            assertNull(coordinator.selectedSetting.value)
            assertTrue(coordinator.backStackOf(AppTab.CHATS).isEmpty())
            assertTrue(coordinator.backStackOf(AppTab.NODES).isEmpty())
            assertEquals(epochBefore + 1, coordinator.radioSheetEpoch.value)
        }

    @Test
    fun `clearPendingLinks clears staged confirmations and bumps radioSheetEpoch`() =
        runTest(UnconfinedTestDispatcher()) {
            val coordinator = NavigationCoordinator(backgroundScope)
            val epochBefore = coordinator.radioSheetEpoch.value
            coordinator.navigateToRoom(roomSessionId, isConnected = false)
            coordinator.navigateToChat(contactUuid)

            coordinator.clearPendingLinks()

            assertNull(coordinator.chatsSelectedRoute.value)
            assertTrue(coordinator.backStackOf(AppTab.CHATS).isEmpty())
            assertEquals(epochBefore + 1, coordinator.radioSheetEpoch.value)
        }

    @Test
    fun `persisted scalar overlays survive same-radio restore while radio switch prunes radio-bound overlays`() =
        runTest(UnconfinedTestDispatcher()) {
            val prefs = InMemoryPreferencesStore()
            val seed = NavigationCoordinator(backgroundScope, prefs)
            seed.restoreNavigationState(activeRadioId = radioA, isConnected = true)
            seed.presentOverlay(ShellOverlayRoute.NodeSettings(contactId))
            val savedJson = seed.navigationStateJsonFlow().first()

            val sameRadio = NavigationCoordinator(backgroundScope, prefs)
            sameRadio.seedSavedNavigationJson(savedJson)
            sameRadio.restoreNavigationState(activeRadioId = radioA, isConnected = true)
            assertEquals(listOf(ShellOverlayRoute.NodeSettings(contactId)), sameRadio.modalStack.value)

            val otherRadio = NavigationCoordinator(backgroundScope, prefs)
            otherRadio.seedSavedNavigationJson(savedJson)
            otherRadio.restoreNavigationState(activeRadioId = radioB, isConnected = true)
            assertTrue(otherRadio.modalStack.value.isEmpty())
        }

    @Test
    fun `restore disconnected sameRadio drops all 11 device-requiring overlays while connected restores them`() =
        runTest(UnconfinedTestDispatcher()) {
            val radioOverlays = listOf(
                ShellOverlayRoute.EditPath(contactId),
                ShellOverlayRoute.NodeAuth(contactId, RemoteNodeRole.REPEATER),
                ShellOverlayRoute.NodeStatus(contactId),
                ShellOverlayRoute.TelemetryHistory(contactId),
                ShellOverlayRoute.NodeTelemetry(contactId),
                ShellOverlayRoute.NodeCli(contactId),
                ShellOverlayRoute.RemoteCli(contactId),
                ShellOverlayRoute.NodeSettings(contactId),
                ShellOverlayRoute.SensorSettings(contactId),
                ShellOverlayRoute.RoomStatus(contactId),
                ShellOverlayRoute.RoomSettings(contactId),
            )
            assertTrue(radioOverlays.all { it.isPersisted && it.dismissOnRadioTeardown })
            val prefs = InMemoryPreferencesStore()
            val seed = NavigationCoordinator(backgroundScope, prefs)
            seed.restoreNavigationState(activeRadioId = radioA, isConnected = true)
            seed.pushModal(ShellSheetRoute.ConnectRadio)
            radioOverlays.forEach { seed.pushModal(it) }
            val savedJson = seed.navigationStateJsonFlow().first()

            val connected = NavigationCoordinator(backgroundScope, prefs)
            connected.seedSavedNavigationJson(savedJson)
            connected.restoreNavigationState(activeRadioId = radioA, isConnected = true)
            assertEquals(listOf(ShellSheetRoute.ConnectRadio) + radioOverlays, connected.modalStack.value)

            val disconnected = NavigationCoordinator(backgroundScope, prefs)
            disconnected.seedSavedNavigationJson(savedJson)
            disconnected.restoreNavigationState(activeRadioId = radioA, isConnected = false)
            assertEquals(listOf(ShellSheetRoute.ConnectRadio), disconnected.modalStack.value)
        }
}

class SendMessageShortcutEnqueueTest {
    private val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
    private val otherRadio = Uuid.normalized("B0000000-0000-0000-0000-000000000002")
    private val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
    private val channelId = Uuid.normalized("D0000000-0000-0000-0000-000000000004")

    @Test
    fun syncingWithServicesIsReadyToQueue() {
        assertTrue(isSendMessageRadioReady(RadioConnectionState.Syncing("dev"), hasServices = true))
        assertTrue(isSendMessageRadioReady(RadioConnectionState.Ready("dev"), hasServices = true))
        assertTrue(!isSendMessageRadioReady(RadioConnectionState.Connecting("dev"), hasServices = true))
        assertTrue(!isSendMessageRadioReady(RadioConnectionState.Syncing("dev"), hasServices = false))
    }

    @Test
    fun confirmDialogMapsEveryNonQueuedOutcome() {
        assertEquals(
            SendMessageShortcutDialog.None,
            sendMessageShortcutDialog(SendMessageShortcutOutcome.Queued),
        )
        assertEquals(
            SendMessageShortcutDialog.TooLong,
            sendMessageShortcutDialog(SendMessageShortcutOutcome.MessageTooLong),
        )
        assertEquals(
            SendMessageShortcutDialog.InvalidRecipient,
            sendMessageShortcutDialog(SendMessageShortcutOutcome.InvalidRecipient),
        )
        assertEquals(
            SendMessageShortcutDialog.NotConnected,
            sendMessageShortcutDialog(SendMessageShortcutOutcome.MustForeground),
        )
    }

    @Test
    fun disconnectedRadioForegrounds() = runTest {
        val outcome = enqueueSendMessageShortcut(
            ShortcutEnqueue(
                request = dmRequest(),
                radioReady = false,
                currentRadioId = radio,
                fetchContact = { contact() },
                fetchChannel = { null },
                enqueueDm = {},
                enqueueChannel = {},
            ),
        )
        assertIs<SendMessageShortcutOutcome.MustForeground>(outcome)
    }

    @Test
    fun missingContactIsInvalid() = runTest {
        val outcome = enqueueSendMessageShortcut(
            ShortcutEnqueue(
                request = dmRequest(),
                radioReady = true,
                currentRadioId = radio,
                fetchContact = { null },
                fetchChannel = { null },
                enqueueDm = {},
                enqueueChannel = {},
            ),
        )
        assertIs<SendMessageShortcutOutcome.InvalidRecipient>(outcome)
    }

    @Test
    fun contactOnAnotherRadioForegrounds() = runTest {
        val outcome = enqueueSendMessageShortcut(
            ShortcutEnqueue(
                request = dmRequest(),
                radioReady = true,
                currentRadioId = radio,
                fetchContact = { contact().copy(radioID = otherRadio) },
                fetchChannel = { null },
                enqueueDm = {},
                enqueueChannel = {},
            ),
        )
        assertIs<SendMessageShortcutOutcome.MustForeground>(outcome)
    }

    @Test
    fun nonChatContactCannotBeEnqueued() = runTest {
        for (type in listOf(ContactType.REPEATER, ContactType.ROOM)) {
            var enqueued = false
            val outcome = enqueueSendMessageShortcut(
                ShortcutEnqueue(
                    request = dmRequest(),
                    radioReady = true,
                    currentRadioId = radio,
                    fetchContact = { contact().copy(typeRawValue = type.raw) },
                    fetchChannel = { null },
                    enqueueDm = { enqueued = true },
                    enqueueChannel = {},
                ),
            )
            assertEquals(SendMessageShortcutOutcome.InvalidRecipient, outcome)
            assertTrue(!enqueued)
        }
    }

    @Test
    fun readyContactEnqueuesTheDm() = runTest {
        var enqueued = false
        val outcome = enqueueSendMessageShortcut(
            ShortcutEnqueue(
                request = dmRequest(),
                radioReady = true,
                currentRadioId = radio,
                fetchContact = { contact() },
                fetchChannel = { null },
                enqueueDm = { enqueued = true },
                enqueueChannel = {},
            ),
        )
        assertEquals(SendMessageShortcutOutcome.Queued, outcome)
        assertTrue(enqueued)
    }

    @Test
    fun readyChannelEnqueuesTheBroadcast() = runTest {
        var enqueued = false
        val outcome = enqueueSendMessageShortcut(
            ShortcutEnqueue(
                request = MeshCoreDeepLink.SendMessage(
                    kind = MeshCoreDeepLink.SendMessage.Kind.CHANNEL,
                    targetId = channelId.value,
                    text = "hi",
                ),
                radioReady = true,
                currentRadioId = radio,
                fetchContact = { null },
                fetchChannel = { channel() },
                enqueueDm = {},
                enqueueChannel = { enqueued = true },
            ),
        )
        assertEquals(SendMessageShortcutOutcome.Queued, outcome)
        assertTrue(enqueued)
    }

    @Test
    fun channelTextOverTheNodeNameBudgetIsRejected() = runTest {
        var enqueued = false
        val nodeName = "RepeaterOne"
        val budget = channelShortcutBudgetBytes(nodeName)
        val outcome = enqueueSendMessageShortcut(
            ShortcutEnqueue(
                request = MeshCoreDeepLink.SendMessage(
                    kind = MeshCoreDeepLink.SendMessage.Kind.CHANNEL,
                    targetId = channelId.value,
                    text = "x".repeat(budget + 1),
                ),
                radioReady = true,
                currentRadioId = radio,
                fetchContact = { null },
                fetchChannel = { channel() },
                enqueueDm = {},
                enqueueChannel = { enqueued = true },
                localNodeName = nodeName,
            ),
        )
        assertEquals(SendMessageShortcutOutcome.MessageTooLong, outcome)
        assertTrue(!enqueued)
    }

    @Test
    fun unslottedChannelShortcutIsRejected() = runTest {
        var enqueued = false
        val outcome = enqueueSendMessageShortcut(
            ShortcutEnqueue(
                request = MeshCoreDeepLink.SendMessage(
                    kind = MeshCoreDeepLink.SendMessage.Kind.CHANNEL,
                    targetId = channelId.value,
                    text = "hi",
                ),
                radioReady = true,
                currentRadioId = radio,
                fetchContact = { null },
                fetchChannel = { channel(slotIndex = null) },
                enqueueDm = {},
                enqueueChannel = { enqueued = true },
            ),
        )
        assertEquals(SendMessageShortcutOutcome.InvalidRecipient, outcome)
        assertTrue(!enqueued)
    }

    private fun dmRequest() = MeshCoreDeepLink.SendMessage(
        kind = MeshCoreDeepLink.SendMessage.Kind.CONTACT,
        targetId = contactId.value,
        text = "hello",
    )

    private fun contact() = testContactDto(
        id = contactId,
        radioID = radio,
        publicKey = ByteArray(32),
        name = "Alice",
        typeRawValue = ContactType.CHAT.raw,
    )

    private fun channel(slotIndex: Int? = 1) = ChannelDto(
        id = channelId,
        radioID = radio,
        name = "Ops",
        secret = ByteArray(16),
        isEnabled = true,
        unreadCount = 0,
        slotIndex = slotIndex,
    )
}
