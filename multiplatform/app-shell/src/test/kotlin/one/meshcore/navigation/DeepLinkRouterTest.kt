package one.meshcore.navigation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.channel.ChannelSecret
import one.meshcore.contact.VContactIdentity
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DeepLinkRouterTest {
    private val ownKey = ByteArray(32) { 0x11 }
    private val strangerKeyHex = ByteArray(32) { 0x22 }.toUppercaseHex()

    private fun contactUrl(keyByte: Int): String {
        val keyHex = ByteArray(32) { keyByte.toByte() }.toUppercaseHex()
        return "meshcore://contact/add?name=Stranger&public_key=$keyHex&type=1"
    }

    private fun channelUrl(secretByte: Int): String {
        val secretHex = ByteArray(16) { secretByte.toByte() }.toUppercaseHex()
        return "meshcore://channel/add?name=General&secret=$secretHex"
    }

    private class Lookups(
        val own: ByteArray? = null,
        val contacts: Set<String> = emptySet(),
        val virtualCliKeys: Set<String> = emptySet(),
        val channels: Set<String> = emptySet(),
        val channelIdsBySecretHex: Map<String, Uuid> = emptyMap(),
        val channelIdsByName: Map<String, Uuid> = emptyMap(),
    ) : DeepLinkLookups {
        override suspend fun ownPublicKey(): ByteArray? = own
        override suspend fun existingContactKeyHexes(): Set<String> = contacts
        override suspend fun isVirtualLocalCliKeyHex(publicKeyHex: String): Boolean = publicKeyHex in virtualCliKeys
        override suspend fun existingChannelSecretHexes(): Set<String> = channels
        override suspend fun channelIdForSecretHex(secretHex: String): Uuid? = channelIdsBySecretHex[secretHex]
        override suspend fun channelIdForName(fullChannelName: String): Uuid? = channelIdsByName[fullChannelName]
    }

    @Test
    fun `a contact link for virtual local CLI is ignored online and offline`() = runTest(UnconfinedTestDispatcher()) {
        val vKey = requireNotNull(VContactIdentity.publicKey(ownKey))
        val vKeyHex = vKey.toUppercaseHex()
        val vUrl = "meshcore://contact/add?name=V&public_key=$vKeyHex&type=1"

        val onlineNav = NavigationCoordinator(backgroundScope)
        val onlineRouter = DeepLinkRouter(onlineNav, Lookups(own = ownKey, contacts = setOf(vKeyHex)))
        assertTrue(onlineRouter.route(vUrl))
        assertTrue(onlineNav.modalStack.value.isEmpty())
        assertNull(onlineNav.selectedContact.value)

        val offlineNav = NavigationCoordinator(backgroundScope)
        val offlineRouter = DeepLinkRouter(
            offlineNav,
            Lookups(own = null, contacts = setOf(vKeyHex), virtualCliKeys = setOf(vKeyHex)),
        )
        assertTrue(offlineRouter.route(vUrl))
        assertTrue(offlineNav.modalStack.value.isEmpty())
        assertNull(offlineNav.selectedContact.value)

        val witnessNav = NavigationCoordinator(backgroundScope)
        val witnessRouter = DeepLinkRouter(
            witnessNav,
            Lookups(own = ownKey, contacts = setOf(strangerKeyHex)),
        )
        assertTrue(witnessRouter.route(contactUrl(0x22)))
        assertEquals(ContactRef.ByPublicKey(strangerKeyHex), witnessNav.selectedContact.value)
    }

    @Test
    fun `a map link centers the Map tab`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertTrue(router.route("meshcore://map?lat=12.5&lon=-40.25"))
        assertEquals(AppTab.MAP, nav.selectedTab.value)
        assertEquals(MapFocusRequest(12.5, -40.25), nav.pendingMapFocus.value)
    }

    @Test
    fun `a contact link for a new key stages the add-contact confirmation`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups(own = ownKey))
        assertTrue(router.route(contactUrl(0x22)))
        val staged = nav.modalStack.value.filterIsInstance<ShellSheetRoute.ConfirmAddContact>().singleOrNull()
        assertEquals(strangerKeyHex, staged?.contact?.publicKey?.toUppercaseHex())
    }

    @Test
    fun `a contact link for an existing key opens the contact detail`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups(own = ownKey, contacts = setOf(strangerKeyHex)))
        assertTrue(router.route(contactUrl(0x22)))
        assertTrue(nav.modalStack.value.isEmpty())
        assertEquals(AppTab.NODES, nav.selectedTab.value)
        assertEquals(ContactRef.ByPublicKey(strangerKeyHex), nav.selectedContact.value)
    }

    @Test
    fun `a contact link for the radio's own key is ignored`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups(own = ownKey))
        assertTrue(router.route(contactUrl(0x11)))
        assertTrue(nav.modalStack.value.isEmpty())
        assertNull(nav.selectedContact.value)
    }

    @Test
    fun `a channel link for a new secret stages the join confirmation`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertTrue(router.route(channelUrl(0x33)))
        val staged = nav.modalStack.value.filterIsInstance<ShellSheetRoute.JoinChannelLink>().singleOrNull()
        assertEquals("General", staged?.channel?.name)
    }

    @Test
    fun `a channel link for an existing secret opens the channel`() = runTest(UnconfinedTestDispatcher()) {
        val secretHex = ByteArray(16) { 0x33 }.toUppercaseHex()
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups(channels = setOf(secretHex)))
        assertTrue(router.route(channelUrl(0x33)))
        assertTrue(nav.modalStack.value.isEmpty())
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        assertEquals(ChatRoute.Channel(ChannelRef.BySecret(secretHex)), nav.chatsSelectedRoute.value)
    }

    @Test
    fun `an unparseable meshcore url is not claimed`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertFalse(router.route("meshcore://map?lat=999&lon=0"))
    }

    @Test
    fun `routeExternalOpen switches to Chats before staging a confirmation`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.selectTab(AppTab.SETTINGS)
        val router = DeepLinkRouter(nav, Lookups(own = ownKey))
        assertTrue(router.routeExternalOpen(contactUrl(0x22)))
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        val staged = nav.modalStack.value.filterIsInstance<ShellSheetRoute.ConfirmAddContact>().singleOrNull()
        assertEquals(strangerKeyHex, staged?.contact?.publicKey?.toUppercaseHex())
    }

    @Test
    fun `routeExternalOpen restores the previous tab when nothing is handled`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.selectTab(AppTab.SETTINGS)
        val router = DeepLinkRouter(nav, Lookups())
        assertFalse(router.routeExternalOpen("meshcore://map?lat=999&lon=0"))
        assertEquals(AppTab.SETTINGS, nav.selectedTab.value)
    }

    @Test
    fun `an unhandled link on Map keeps Back returning to the origin chat`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        nav.navigateToChat(CONTACT_ROW_ID)
        nav.navigateToMap(1.5, -2.5)
        val router = DeepLinkRouter(nav, Lookups())
        assertFalse(router.routeExternalOpen("meshcore://map?lat=999&lon=0"))
        assertEquals(AppTab.MAP, nav.selectedTab.value)
        assertTrue(nav.handleSystemBack())
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
    }

    @Test
    fun `a hashtag link for a joined channel opens it`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val secretHex = ChannelSecret.hashtagChannelSecret("wardriving").toUppercaseHex()
        val router = DeepLinkRouter(nav, Lookups(channelIdsBySecretHex = mapOf(secretHex to CHANNEL_ROW_ID)))
        assertTrue(router.route("meshcoreone://hashtag/wardriving"))
        assertEquals(AppTab.CHATS, nav.selectedTab.value)
        assertEquals(ChatRoute.Channel(ChannelRef.ById(CHANNEL_ROW_ID)), nav.chatsSelectedRoute.value)
        assertTrue(nav.modalStack.value.isEmpty())
    }

    @Test
    fun `a hashtag link for an unjoined channel stages the join confirmation`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertTrue(router.route("meshcoreone://hashtag/wardriving"))
        assertEquals(
            listOf(ShellSheetRoute.JoinHashtagFromMessage("wardriving")),
            nav.modalStack.value,
        )
        assertNull(nav.chatsSelectedRoute.value)
    }

    @Test
    fun `routeExternalOpen claims a hashtag link instead of restoring the previous tab`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = NavigationCoordinator(backgroundScope)
            nav.selectTab(AppTab.SETTINGS)
            val router = DeepLinkRouter(nav, Lookups())
            assertTrue(router.routeExternalOpen("meshcoreone://hashtag/wardriving"))
            assertEquals(AppTab.CHATS, nav.selectedTab.value)
        }

    @Test
    fun `the launcher shortcut urls select their places in the app`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())

        nav.selectTab(AppTab.SETTINGS)
        assertTrue(router.route("meshcore://chats"))
        assertEquals(AppTab.CHATS, nav.selectedTab.value)

        assertTrue(router.route("meshcore://map"))
        assertEquals(AppTab.MAP, nav.selectedTab.value)
        assertNull(nav.pendingMapFocus.value)

        assertTrue(router.route("meshcore://status"))
        assertEquals(AppTab.SETTINGS, nav.selectedTab.value)
        assertEquals(SettingsDestination.Device.DeviceInfo, nav.selectedSetting.value)
    }

    @Test
    fun `a map link with coordinates still focuses the map rather than the bare shortcut`() =
        runTest(UnconfinedTestDispatcher()) {
            val nav = NavigationCoordinator(backgroundScope)
            val router = DeepLinkRouter(nav, Lookups())
            assertTrue(router.route("meshcore://map?lat=1.5&lon=2.5"))
            assertEquals(MapFocusRequest(1.5, 2.5), nav.pendingMapFocus.value)
        }

    @Test
    fun `a map fragment still centers the map`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertTrue(router.route("meshcore://map?lat=12.5&lon=-40.25#pin"))
        assertEquals(MapFocusRequest(12.5, -40.25), nav.pendingMapFocus.value)
    }

    @Test
    fun `a channel fragment still stages the join`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertTrue(router.route("${channelUrl(0x33)}#note"))
        val staged = nav.modalStack.value.filterIsInstance<ShellSheetRoute.JoinChannelLink>().singleOrNull()
        assertEquals("General", staged?.channel?.name)
    }

    @Test
    fun `a contact link keeps an encoded plus through a fragment`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups(own = ownKey))
        val url = "meshcore://contact/add?name=C%2B%2B&public_key=$strangerKeyHex&type=1#card"
        assertTrue(router.route(url))
        val staged = nav.modalStack.value.filterIsInstance<ShellSheetRoute.ConfirmAddContact>().singleOrNull()
        assertEquals("C++", staged?.contact?.name)
    }

    @Test
    fun `a send url keeps a literal plus in the text`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertTrue(router.route("meshcore://send?kind=contact&name=Alice&text=hello+world#tail"))
        val staged = nav.modalStack.value.filterIsInstance<ShellDialogRoute.SendMessageConfirm>().singleOrNull()
        assertEquals("hello+world", staged?.request?.text)
    }

    @Test
    fun `userinfo and a bad escape do not move the map`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertFalse(router.route("meshcore://user@map?lat=12.5&lon=-40.25"))
        assertFalse(router.route("meshcore://map:80?lat=12.5&lon=-40.25"))
        assertFalse(router.route("meshcore://map\\x?lat=12.5&lon=-40.25"))
        assertFalse(router.route("meshcore://map?lat=1%ZZ&lon=2"))
        assertNull(nav.pendingMapFocus.value)
    }

    @Test
    fun `a send url stages the shortcut send`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertTrue(
            router.route(
                "meshcore://send?kind=channel&id=B0000000-0000-0000-0000-000000000002&text=status",
            ),
        )
        val staged = assertIs<ShellDialogRoute.SendMessageConfirm>(nav.modalStack.value.singleOrNull())
        assertEquals(MeshCoreDeepLink.SendMessage.Kind.CHANNEL, staged.request.kind)
        assertEquals("status", staged.request.text)
    }

    @Test
    fun `an advert url stages the shortcut advert`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertTrue(router.route("meshcore://advert?reach=flood"))
        val staged = assertIs<ShellDialogRoute.SendAdvertConfirm>(nav.modalStack.value.singleOrNull())
        assertEquals(true, staged.request.flood)
    }

    @Test
    fun `an unknown meshcore host is not claimed`() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val router = DeepLinkRouter(nav, Lookups())
        assertFalse(router.route("meshcore://garbage"))
    }

    private companion object {
        val CHANNEL_ROW_ID = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        val CONTACT_ROW_ID = Uuid.normalized("B0000000-0000-0000-0000-000000000001")
    }
}
