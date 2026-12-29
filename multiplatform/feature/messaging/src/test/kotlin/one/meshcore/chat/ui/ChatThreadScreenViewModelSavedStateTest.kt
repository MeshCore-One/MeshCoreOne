package one.meshcore.chat.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.channel.ChannelInfoController
import one.meshcore.channel.ChannelService
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatCoordinatorRegistry
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.DraftStore
import one.meshcore.chat.FakeChatThreadStore
import one.meshcore.model.Uuid
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.testing.testChannelDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.ui.ChatDestination
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadScreenViewModelSavedStateTest {
    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun updatedChatRouteRestoresAcrossSavedStateHandleRecreation() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        val channelId = Uuid.normalized("C0000000-0000-0000-0000-000000000007")
        val initialRoute = ChatRoute.Direct(contact = ContactRef.ById(contactId), displayTitle = "Alice")
        val updatedRoute = ChatRoute.Channel(channel = ChannelRef.ById(channelId), displayTitle = "Ops")
        val handle = SavedStateHandle()

        val resolve: suspend (ChatRoute) -> ChatDestination? = { route ->
            when (route) {
                is ChatRoute.Direct -> ChatDestination(
                    conversationID = ChatConversationID.dm(
                        radioId,
                        route.contact.idOrNull ?: contactId,
                    ),
                    title = route.displayTitle ?: route.contact.routeKey,
                    contact = null,
                )
                is ChatRoute.Channel -> ChatDestination(
                    conversationID = ChatConversationID.channel(radioId, route.channel.idOrNull ?: channelId),
                    title = route.displayTitle ?: route.channel.routeKey,
                    contact = null,
                )
                is ChatRoute.Room -> null
            }
        }

        val firstVm = ChatThreadScreenViewModel(
            route = initialRoute,
            savedStateHandle = handle,
            resolveDestination = resolve,
        )
        advanceUntilIdle()
        assertEquals("Alice", firstVm.destination.value?.title)

        firstVm.updateRoute(updatedRoute)
        advanceUntilIdle()
        assertEquals("Ops", firstVm.destination.value?.title)

        val restoredVm = ChatThreadScreenViewModel(
            route = initialRoute,
            savedStateHandle = handle,
            resolveDestination = resolve,
        )
        advanceUntilIdle()

        assertEquals(ChatConversationID.channel(radioId, channelId), restoredVm.destination.value?.conversationID)
        assertEquals("Ops", restoredVm.destination.value?.title)
    }

    @Test
    fun reconcileThreadSessionMountsLiveSessionWithNonNullStores() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000002")
        val channelId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        val route = ChatRoute.Channel(channel = ChannelRef.ById(channelId), displayTitle = "General")
        val store = FakeChatThreadStore()
        val registry = ChatCoordinatorRegistry(store, backgroundScope, testDispatcher)
        val draftEditors = ChatDraftEditors(DraftStore.create(InMemoryPreferencesStore()), backgroundScope)
        val viewModelStore = ViewModelStore()
        val vm = ChatThreadScreenViewModel(
            route = route,
            savedStateHandle = SavedStateHandle(),
            resolveDestination = {
                ChatDestination(
                    conversationID = ChatConversationID.channel(radioId, channelId),
                    title = "General",
                    contact = null,
                )
            },
            liveStores = ChatThreadLiveStores(
                registry = { id -> if (id == radioId) registry else null },
                store = { id -> if (id == radioId) store else null },
                draftEditors = { draftEditors },
            ),
        )
        viewModelStore.put("thread", vm)
        try {
            advanceUntilIdle()
            assertTrue(vm.hasLiveSession.value)
        } finally {
            viewModelStore.clear()
            advanceUntilIdle()
        }
    }

    @Test
    fun dmComposerUses158ByteLimit() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000003")
        val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
        val route = ChatRoute.Direct(contact = ContactRef.ById(contactId), displayTitle = "Bob")
        val store = FakeChatThreadStore()
        val registry = ChatCoordinatorRegistry(store, backgroundScope, testDispatcher)
        val draftEditors = ChatDraftEditors(DraftStore.create(InMemoryPreferencesStore()), backgroundScope)
        val viewModelStore = ViewModelStore()
        val vm = ChatThreadScreenViewModel(
            route = route,
            savedStateHandle = SavedStateHandle(),
            resolveDestination = {
                ChatDestination(
                    conversationID = ChatConversationID.dm(radioId, contactId),
                    title = "Bob",
                    contact = null,
                )
            },
            liveStores = ChatThreadLiveStores(
                registry = { id -> if (id == radioId) registry else null },
                store = { id -> if (id == radioId) store else null },
                draftEditors = { draftEditors },
            ),
        )
        viewModelStore.put("dm-thread", vm)
        try {
            advanceUntilIdle()
            assertTrue(vm.hasLiveSession.value)
            assertEquals(158, vm.composerState.value.maxBytes)
            assertEquals(ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES, vm.composerState.value.maxBytes)

            vm.setComposerText("a".repeat(158))
            advanceUntilIdle()
            assertFalse(vm.composerState.value.isOverLimit)

            vm.setComposerText("a".repeat(159))
            advanceUntilIdle()
            assertTrue(vm.composerState.value.isOverLimit)
        } finally {
            viewModelStore.clear()
            advanceUntilIdle()
        }
    }

    @Test
    fun channelByteBudgetClampsOverlongMultiByteLocalNodeNameTo31Bytes() {
        val channelId = ChatConversationID.channel(
            Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
            Uuid.normalized("C0000000-0000-0000-0000-000000000000"),
        )

        val overlongAscii = "A".repeat(40)
        assertEquals(ChatConstants.MAX_USABLE_NAME_BYTES, composerSenderNameByteCount(overlongAscii))
        assertEquals(
            ChatConstants.MAX_CHANNEL_MESSAGE_TOTAL_LENGTH_BYTES - ChatConstants.MAX_USABLE_NAME_BYTES - 2,
            composerByteBudget(channelId, overlongAscii),
        )

        val overlongMultiByte = "あ".repeat(14)
        assertEquals(30, composerSenderNameByteCount(overlongMultiByte))
        assertEquals(
            ChatConstants.MAX_CHANNEL_MESSAGE_TOTAL_LENGTH_BYTES - 30 - 2,
            composerByteBudget(channelId, overlongMultiByte),
        )
    }

    @Test
    fun unslottedChannelIsReadOnlyBlocksSendAndDeletesLocallyOffline() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000010")
        val pk = ByteArray(32) { 0x71 }
        val unslotted = testChannelDto(
            radioID = radioId,
            name = "#archived",
            slotIndex = null,
            secret = ByteArray(16) { 0x22 },
        )
        val slotted = testChannelDto(
            radioID = radioId,
            name = "#live",
            slotIndex = 2,
            secret = ByteArray(16) { 0x23 },
        )
        val store = FakeChatThreadStore()
        val registry = ChatCoordinatorRegistry(store, backgroundScope, testDispatcher)
        val draftEditors = ChatDraftEditors(DraftStore.create(InMemoryPreferencesStore()), backgroundScope)

        TestRustRuntime("mc1-thread-unslotted-").use { runtime ->
            runBlocking {
                runtime.seedBackup(
                    devices = listOf(testDeviceDto(radioID = radioId, publicKey = pk)),
                    channels = listOf(unslotted, slotted),
                )
            }
            val rustStore = RustConversationListStore(runtime.hostProvider)
            val offlineService = ChannelService(runtime.host, rustStore)
            val clearedNotifications = mutableListOf<Pair<Uuid, Uuid>>()
            val removedShortcuts = mutableListOf<Pair<Uuid, Uuid>>()

            val viewModelStore = ViewModelStore()
            val vm = ChatThreadScreenViewModel(
                route = ChatRoute.Channel(channel = ChannelRef.ById(unslotted.id), displayTitle = unslotted.name),
                savedStateHandle = SavedStateHandle(),
                resolveDestination = { route ->
                    val target = when ((route as ChatRoute.Channel).channel.idOrNull) {
                        slotted.id -> slotted
                        else -> unslotted
                    }
                    ChatDestination(
                        conversationID = ChatConversationID.channel(radioId, target.id),
                        title = target.name,
                        contact = null,
                        channel = target,
                    )
                },
                liveStores = ChatThreadLiveStores(
                    registry = { id -> if (id == radioId) registry else null },
                    store = { id -> if (id == radioId) store else null },
                    draftEditors = { draftEditors },
                ),
                radioPorts = ChatThreadRadioPorts(
                    offlineChannelService = { offlineService },
                    channelInfoDependencies = {
                        ChannelInfoController.Dependencies(
                            channelService = { null },
                            offlineChannelService = { offlineService },
                            radioId = { radioId },
                            persistNotificationLevel = { _, _ -> },
                            persistPinned = { _, _ -> },
                            persistFloodScope = { _, _ -> },
                            clearChannelNotifications = { chId, rId -> clearedNotifications += chId to rId },
                            removeChannelShortcut = { chId, rId -> removedShortcuts += chId to rId },
                        )
                    },
                ),
            )
            viewModelStore.put("unslotted-thread", vm)
            try {
                advanceUntilIdle()
                assertTrue(vm.isChannelUnslotted.value)
                assertFalse(vm.sendMessageAdmitting("cannot send while unslotted"))

                var deletedCallbackFired = false
                assertTrue(vm.deleteChannel { deletedCallbackFired = true })
                assertTrue(deletedCallbackFired)
                assertEquals(listOf(unslotted.id to radioId), clearedNotifications)
                assertEquals(listOf(unslotted.id to radioId), removedShortcuts)
                assertTrue(runBlocking { rustStore.fetchChannels(radioId) }.none { it.id == unslotted.id })

                vm.updateRoute(ChatRoute.Channel(channel = ChannelRef.ById(slotted.id), displayTitle = slotted.name))
                advanceUntilIdle()
                assertFalse(vm.isChannelUnslotted.value)
            } finally {
                viewModelStore.clear()
                advanceUntilIdle()
            }
        }
    }

    @Test
    fun slottedChannelDeleteClearsFirmwareSlotAndDeletesLocalRow() = runTest(testDispatcher) {
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000011")
        val pk = ByteArray(32) { 0x72 }
        val link = TestMeshLink(
            publicKey = pk,
            initialChannels = mapOf(
                0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
                3 to ("Ops" to ByteArray(16) { 0x33 }),
            ),
        )
        val store = FakeChatThreadStore()
        val registry = ChatCoordinatorRegistry(store, backgroundScope, testDispatcher)
        val draftEditors = ChatDraftEditors(DraftStore.create(InMemoryPreferencesStore()), backgroundScope)

        TestRustRuntime("mc1-thread-slotted-delete-").use { runtime ->
            val activeRadio = runBlocking {
                runtime.seedBackup(devices = listOf(testDeviceDto(radioID = radioId, publicKey = pk)))
                runtime.connectLink(link)
            }
            val rustStore = RustConversationListStore(runtime.hostProvider)
            val service = ChannelService(runtime.host, rustStore)
            val slotted = runBlocking { checkNotNull(service.getChannelBySlot(activeRadio, 3)) }

            val viewModelStore = ViewModelStore()
            val vm = ChatThreadScreenViewModel(
                route = ChatRoute.Channel(channel = ChannelRef.ById(slotted.id), displayTitle = slotted.name),
                savedStateHandle = SavedStateHandle(),
                resolveDestination = {
                    ChatDestination(
                        conversationID = ChatConversationID.channel(activeRadio, slotted.id),
                        title = slotted.name,
                        contact = null,
                        channel = slotted,
                    )
                },
                liveStores = ChatThreadLiveStores(
                    registry = { id -> if (id == activeRadio) registry else null },
                    store = { id -> if (id == activeRadio) store else null },
                    draftEditors = { draftEditors },
                ),
                radioPorts = ChatThreadRadioPorts(
                    channelInfoDependencies = {
                        ChannelInfoController.Dependencies(
                            channelService = { service },
                            radioId = { activeRadio },
                            persistNotificationLevel = { _, _ -> },
                            persistPinned = { _, _ -> },
                            persistFloodScope = { _, _ -> },
                        )
                    },
                ),
            )
            viewModelStore.put("slotted-thread", vm)
            try {
                advanceUntilIdle()
                assertFalse(vm.isChannelUnslotted.value)

                var deletedCallbackFired = false
                assertTrue(vm.deleteChannel { deletedCallbackFired = true })
                assertTrue(deletedCallbackFired)

                val clearFrame = link.sentFrames.last { it.size == 50 && (it[0].toInt() and 0xFF) == 0x20 }
                assertEquals(3, clearFrame[1].toInt() and 0xFF)
                assertTrue(clearFrame.copyOfRange(2, 50).all { it == 0.toByte() })
                assertTrue(runBlocking { rustStore.fetchChannels(activeRadio) }.none { it.id == slotted.id })
            } finally {
                viewModelStore.clear()
                advanceUntilIdle()
            }
        }
    }
}
