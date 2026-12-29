package one.meshcore.navigation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.NodeAuthPurpose
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LaunchRouteTest {

    private val radioA = Uuid.normalized("00000000-0000-0000-0000-00000000000a")
    private val radioB = Uuid.normalized("00000000-0000-0000-0000-00000000000b")

    @Test
    fun `parse covers all tabs, aliases, chats, nodes, map, tools, and settings`() {
        assertEquals(LaunchRoute.Tab(AppTab.CHATS), LaunchRoute.parse("chats"))
        assertEquals(LaunchRoute.Tab(AppTab.NODES), LaunchRoute.parse("nodes"))
        assertEquals(LaunchRoute.Tab(AppTab.NODES), LaunchRoute.parse("contacts"))
        assertEquals(LaunchRoute.Tab(AppTab.MAP), LaunchRoute.parse("/map/"))
        assertEquals(LaunchRoute.Tab(AppTab.TOOLS), LaunchRoute.parse("  TOOLS  "))
        assertEquals(LaunchRoute.Tab(AppTab.SETTINGS), LaunchRoute.parse("settings"))

        assertEquals(LaunchRoute.Channel("0"), LaunchRoute.parse("chats/channel/0"))
        assertEquals(LaunchRoute.Channel("#MC1Lab"), LaunchRoute.parse("chats/channel/#MC1Lab"))
        assertEquals(LaunchRoute.DirectMessage("Oscar"), LaunchRoute.parse("chats/dm/Oscar"))
        assertEquals(LaunchRoute.DirectMessage("Oscar"), LaunchRoute.parse("chats/direct/Oscar"))
        assertEquals(LaunchRoute.Room("Coruna"), LaunchRoute.parse("chats/room/Coruna"))

        assertEquals(LaunchRoute.Discovery, LaunchRoute.parse("nodes/discovery"))
        assertEquals(LaunchRoute.Watchlist, LaunchRoute.parse("contacts/watchlist"))
        assertEquals(
            LaunchRoute.Contact("Hercules", ContactType.REPEATER, LaunchRoute.ContactAction.ADMIN),
            LaunchRoute.parse("repeater-admin/Hercules"),
        )
        assertEquals(
            LaunchRoute.Contact("Hercules", ContactType.REPEATER, LaunchRoute.ContactAction.ADMIN),
            LaunchRoute.parse("nodes/repeater/Hercules/admin"),
        )
        assertEquals(
            LaunchRoute.Contact("Coruna", ContactType.ROOM, LaunchRoute.ContactAction.JOIN_ROOM),
            LaunchRoute.parse("nodes/contact/Coruna/join"),
        )
        assertEquals(
            LaunchRoute.Contact("Farum", ContactType.SENSOR, LaunchRoute.ContactAction.TELEMETRY),
            LaunchRoute.parse("nodes/sensor/Farum/telemetry"),
        )
        assertEquals(
            LaunchRoute.MapCoordinate(43.3859, -8.4065),
            LaunchRoute.parse("map/43.3859,-8.4065"),
        )

        assertEquals(LaunchRoute.Tool(ToolSelection.TRACE_PATH), LaunchRoute.parse("tools/trace-path"))
        assertEquals(LaunchRoute.Tool(ToolSelection.TRACE_PATH), LaunchRoute.parse("tools/trace"))
        assertEquals(LaunchRoute.Tool(ToolSelection.LINE_OF_SIGHT), LaunchRoute.parse("tools/los"))
        assertEquals(LaunchRoute.Tool(ToolSelection.RX_LOG), LaunchRoute.parse("tools/rx-log"))
        assertEquals(LaunchRoute.Tool(ToolSelection.LIVE_MAP), LaunchRoute.parse("tools/live-map"))
        assertEquals(LaunchRoute.Tool(ToolSelection.NOISE_FLOOR), LaunchRoute.parse("tools/noise-floor"))
        assertEquals(LaunchRoute.Tool(ToolSelection.NODE_DISCOVERY), LaunchRoute.parse("tools/node-discovery"))
        assertEquals(LaunchRoute.Tool(ToolSelection.CLI), LaunchRoute.parse("tools/cli"))

        assertEquals(
            LaunchRoute.Setting(SettingsDestination.Device.DeviceInfo),
            LaunchRoute.parse("settings/device-info"),
        )
        assertEquals(
            LaunchRoute.Setting(SettingsDestination.Filtering.BlocksAndFilters),
            LaunchRoute.parse("settings/blocks"),
        )
        assertEquals(
            LaunchRoute.Setting(SettingsDestination.App.Backup),
            LaunchRoute.parse("settings/backup"),
        )
    }

    @Test
    fun `parse rejects empty, unknown, and out-of-range inputs`() {
        assertNull(LaunchRoute.parse(null))
        assertNull(LaunchRoute.parse(""))
        assertNull(LaunchRoute.parse("   ///  "))
        assertNull(LaunchRoute.parse("unknown/tab"))
        assertNull(LaunchRoute.parse("chats/channel"))
        assertNull(LaunchRoute.parse("chats/channel/0/extra"))
        assertNull(LaunchRoute.parse("repeater-admin"))
        assertNull(LaunchRoute.parse("nodes/contact/Oscar/unknown"))
        assertNull(LaunchRoute.parse("map/91.0,0.0"))
        assertNull(LaunchRoute.parse("map/0.0,181.0"))
        assertNull(LaunchRoute.parse("map/NaN,0.0"))
        assertNull(LaunchRoute.parse("map/not-a-coord"))
        assertNull(LaunchRoute.parse("tools/not-a-tool"))
        assertNull(LaunchRoute.parse("settings/not-a-setting"))
    }

    @Test
    fun `matchChannel resolves slot index first then diacritic-folded name`() {
        val channels = listOf(
            sampleChannel(radioA, index = 0, name = "Public"),
            sampleChannel(radioA, index = 1, name = "#MC1Lab"),
            sampleChannel(radioA, index = 2, name = "Ops Norte"),
        )
        assertEquals(channels[0], LaunchRoute.matchChannel("0", channels))
        assertEquals(channels[1], LaunchRoute.matchChannel("#MC1Lab", channels))
        assertEquals(channels[1], LaunchRoute.matchChannel("mc1lab", channels))
        assertEquals(channels[2], LaunchRoute.matchChannel("ops", channels))
        assertEquals(channels[2], LaunchRoute.matchChannel("norte", channels))
        assertNull(LaunchRoute.matchChannel("#", channels))
        assertNull(LaunchRoute.matchChannel("missing", channels))
    }

    @Test
    fun `matchContact enforces type filter and diacritic or key prefix matching`() {
        val oscar = sampleContact(radioA, name = "Óscar Pastoriza", type = ContactType.CHAT, keyByte = 0x1a)
        val hercules = sampleContact(radioA, name = "Hércules Tower", type = ContactType.REPEATER, keyByte = 0x2b)
        val contacts = listOf(oscar, hercules)

        assertEquals(oscar, LaunchRoute.matchContact("oscar", ContactType.CHAT, contacts))
        assertEquals(hercules, LaunchRoute.matchContact("Hercules", ContactType.REPEATER, contacts))
        assertEquals(hercules, LaunchRoute.matchContact("2b2b", null, contacts))
        assertNull(LaunchRoute.matchContact("Hercules", ContactType.CHAT, contacts))

        val virtualCli = sampleContact(radioA, name = "Local CLI", type = ContactType.CHAT, keyByte = 0x3c)
            .copy(isVirtualLocalCli = true)
        assertNull(LaunchRoute.matchContact("Local CLI", ContactType.CHAT, listOf(virtualCli, oscar)))
        assertNull(LaunchRoute.matchContact("3c3c", null, listOf(virtualCli, oscar)))
        assertEquals(oscar, LaunchRoute.matchContact("oscar", ContactType.CHAT, listOf(virtualCli, oscar)))
    }

    @Test
    fun `applyLaunchRoute respects radioID partitioning and handles room, admin, and telemetry overlays`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = NavigationCoordinator(backgroundScope)
            val channelA = sampleChannel(radioA, index = 0, name = "Public")
            val channelB = sampleChannel(radioB, index = 0, name = "OtherRadio")
            val oscar = sampleContact(radioA, name = "Óscar Pastoriza", type = ContactType.CHAT, keyByte = 0x11)
            val hercules = sampleContact(radioA, name = "Hércules Tower", type = ContactType.REPEATER, keyByte = 0x22)
            val coruna = sampleContact(radioA, name = "Coruña room", type = ContactType.ROOM, keyByte = 0x33)
            val farum = sampleContact(radioA, name = "Farum Finisterrae", type = ContactType.SENSOR, keyByte = 0x44)
            val joinedRoom = sampleSession(radioA, name = "Joined Room", isConnected = true, keyByte = 0x55)
            val disconnectedRoom = sampleSession(radioA, name = "Offline Room", isConnected = false, keyByte = 0x66)

            val channelsByRadio = mapOf(radioA to listOf(channelA), radioB to listOf(channelB))
            val contactsByRadio = mapOf(radioA to listOf(oscar, hercules, coruna, farum))
            val sessionsByRadio = mapOf(radioA to listOf(joinedRoom, disconnectedRoom))
            suspend fun apply(route: LaunchRoute) = nav.applyLaunchRoute(
                route = route,
                activeRadioId = radioA,
                fetchChannels = { channelsByRadio[it].orEmpty() },
                fetchContacts = { contactsByRadio[it].orEmpty() },
                fetchRoomSessions = { sessionsByRadio[it].orEmpty() },
            )

            apply(LaunchRoute.Channel("0"))
            assertEquals(AppTab.CHATS, nav.selectedTab.value)
            assertEquals(
                ChatRoute.Channel(ChannelRef.ById(channelA.id), displayTitle = "Public"),
                nav.chatsSelectedRoute.value,
            )

            apply(LaunchRoute.DirectMessage("oscar"))
            assertEquals(
                ChatRoute.Direct(ContactRef.ById(oscar.id), displayTitle = "Óscar Pastoriza"),
                nav.chatsSelectedRoute.value,
            )

            apply(LaunchRoute.Room("Joined"))
            assertEquals(
                ChatRoute.Room(joinedRoom.id.value, displayTitle = "Joined Room"),
                nav.chatsSelectedRoute.value,
            )

            apply(LaunchRoute.Room("Offline"))
            assertEquals(listOf(ShellOverlayRoute.RoomAuth(disconnectedRoom.id.value)), nav.modalStack.value)

            apply(LaunchRoute.Room("Coruna"))
            assertEquals(AppTab.NODES, nav.selectedTab.value)
            assertEquals(ContactRef.ById(coruna.id), nav.selectedContact.value)
            assertEquals(
                listOf(ShellOverlayRoute.NodeAuth(coruna.id.value, RemoteNodeRole.ROOM_SERVER, NodeAuthPurpose.JOIN)),
                nav.modalStack.value,
            )

            apply(LaunchRoute.Contact("Hercules", ContactType.REPEATER, LaunchRoute.ContactAction.ADMIN))
            assertEquals(ContactRef.ById(hercules.id), nav.selectedContact.value)
            assertEquals(
                listOf(ShellOverlayRoute.NodeAuth(hercules.id.value, RemoteNodeRole.REPEATER, NodeAuthPurpose.MANAGE)),
                nav.modalStack.value,
            )

            apply(LaunchRoute.Contact("Oscar", null, LaunchRoute.ContactAction.TELEMETRY))
            assertEquals(listOf(ShellOverlayRoute.NodeTelemetry(oscar.id.value)), nav.modalStack.value)

            apply(LaunchRoute.Contact("Farum", ContactType.SENSOR, LaunchRoute.ContactAction.TELEMETRY))
            assertEquals(
                listOf(ShellOverlayRoute.NodeAuth(farum.id.value, RemoteNodeRole.SENSOR, NodeAuthPurpose.TELEMETRY)),
                nav.modalStack.value,
            )

            apply(LaunchRoute.Setting(SettingsDestination.App.Backup))
            assertEquals(AppTab.SETTINGS, nav.selectedTab.value)
            assertEquals(SettingsDestination.App.Backup, nav.selectedSetting.value)
            assertTrue(nav.modalStack.value.isEmpty())

            apply(LaunchRoute.Tool(ToolSelection.TRACE_PATH))
            assertEquals(AppTab.TOOLS, nav.selectedTab.value)
            assertEquals(ToolSelection.TRACE_PATH, nav.selectedTool.value)

            apply(LaunchRoute.MapCoordinate(43.3859, -8.4065))
            assertEquals(AppTab.MAP, nav.selectedTab.value)
            assertEquals(MapFocusRequest(43.3859, -8.4065), nav.pendingMapFocus.value)
        }

    @Test
    fun `applyLaunchRoute warns and falls back when radioID is missing or query unmatched`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = NavigationCoordinator(backgroundScope)
            val warnings = mutableListOf<String>()

            nav.applyLaunchRoute(LaunchRoute.Watchlist, activeRadioId = null, onWarning = warnings::add)
            assertEquals(AppTab.NODES, nav.selectedTab.value)
            assertEquals(1, warnings.size)

            nav.applyLaunchRoute(
                LaunchRoute.Channel("missing"),
                activeRadioId = radioA,
                onWarning = warnings::add,
            )
            assertEquals(AppTab.CHATS, nav.selectedTab.value)
            assertEquals(2, warnings.size)
            assertIs<String>(warnings.last())
        }

    private fun sampleChannel(radioId: Uuid, index: Int, name: String): ChannelDto = ChannelDto(
        id = Uuid.random(),
        radioID = radioId,
        slotIndex = index,
        name = name,
        secret = ByteArray(16) { index.toByte() },
        isEnabled = true,
        unreadCount = 0,
    )

    private fun sampleContact(radioId: Uuid, name: String, type: ContactType, keyByte: Int): ContactDto = ContactDto(
        id = Uuid.random(),
        radioID = radioId,
        publicKey = ByteArray(32) { keyByte.toByte() },
        name = name,
        typeRawValue = type.raw,
        flags = 0,
        outPathLength = 0,
        outPath = ByteArray(0),
        lastAdvertTimestamp = 0L,
        latitude = 0.0,
        longitude = 0.0,
        lastModified = 0L,
        isBlocked = false,
        isMuted = false,
        isFavorite = false,
        unreadCount = 0,
    )

    private fun sampleSession(radioId: Uuid, name: String, isConnected: Boolean, keyByte: Int): RemoteNodeSessionDto =
        RemoteNodeSessionDto(
            id = Uuid.random(),
            radioID = radioId,
            publicKey = ByteArray(32) { keyByte.toByte() },
            name = name,
            role = RemoteNodeRole.ROOM_SERVER,
            latitude = 0.0,
            longitude = 0.0,
            isConnected = isConnected,
            permissionLevel = RoomPermissionLevel.GUEST,
            unreadCount = 0,
        )
}
