package one.meshcore.navigation

import one.meshcore.channel.ChannelSecret
import one.meshcore.chat.text.HashtagDeeplink
import one.meshcore.contact.VContactIdentity
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex

interface DeepLinkLookups {
    suspend fun ownPublicKey(): ByteArray?

    suspend fun existingContactKeyHexes(): Set<String>

    suspend fun isVirtualLocalCliKeyHex(publicKeyHex: String): Boolean = false

    suspend fun existingChannelSecretHexes(): Set<String>

    suspend fun contactIdForPublicKeyHex(publicKeyHex: String): Uuid? = null

    suspend fun channelIdForSecretHex(secretHex: String): Uuid? = null

    suspend fun channelIdForName(fullChannelName: String): Uuid? = null
}

class DeepLinkRouter(private val coordinator: NavigationCoordinator, private val lookups: DeepLinkLookups) {
    suspend fun route(url: String): Boolean {
        val parsed = MeshCoreUrlParser.parse(url)
        if (parsed != null) {
            handleDeepLink(parsed)
            return true
        }
        val rawName = HashtagDeeplink.channelNameFromUrl(url)
        if (rawName != null) {
            handleHashtag(rawName)
            return true
        }
        val destination = AppShortcutDestination.parse(url)
        if (destination != null) {
            openShortcutDestination(destination)
            return true
        }
        return false
    }

    private suspend fun handleDeepLink(link: MeshCoreDeepLink) {
        when (link) {
            is MeshCoreDeepLink.Map -> coordinator.navigateToMap(link.latitude, link.longitude)
            is MeshCoreDeepLink.Contact -> handleContact(link)
            is MeshCoreDeepLink.Channel -> handleChannel(link)
            is MeshCoreDeepLink.SendMessage -> coordinator.stageSendMessage(link)
            is MeshCoreDeepLink.SendAdvert -> coordinator.stageSendAdvert(link)
        }
    }

    suspend fun routeExternalOpen(url: String): Boolean {
        val previousTab = coordinator.selectedTab.value
        val previousMapReturn = coordinator.mapReturnTabIndex
        coordinator.selectTab(AppTab.CHATS)
        val handled = route(url)
        if (!handled) {
            coordinator.selectTab(previousTab)
            coordinator.mapReturnTabIndex = previousMapReturn
        }
        return handled
    }

    private suspend fun handleContact(contact: MeshCoreDeepLink.Contact) {
        if (lookups.isVirtualLocalCliKeyHex(contact.publicKey.toUppercaseHex())) return
        when (
            val action = ChatLinkRouter.routeContact(
                contact = contact,
                ownPublicKey = lookups.ownPublicKey(),
                existingContactKeyHexes = lookups.existingContactKeyHexes(),
            )
        ) {
            is ContactLinkRoute.Ignore -> Unit
            is ContactLinkRoute.OpenContactDetail -> {
                val keyHex = action.contact.publicKey.toUppercaseHex()
                val ref = lookups.contactIdForPublicKeyHex(keyHex)?.let(ContactRef::ById)
                    ?: ContactRef.ByPublicKey(keyHex)
                coordinator.navigateToContactDetail(ref)
            }
            is ContactLinkRoute.ConfirmAddContact -> coordinator.stageContactLink(action.contact)
        }
    }

    private suspend fun handleHashtag(rawChannelName: String) {
        val fullName = HashtagDeeplink.fullChannelName(rawChannelName) ?: return
        val secretHex = ChannelSecret.hashSecret(fullName).toUppercaseHex()
        val localId = lookups.channelIdForSecretHex(secretHex) ?: lookups.channelIdForName(fullName)
        if (localId != null) coordinator.navigateToChannel(localId) else coordinator.stageHashtagLink(rawChannelName)
    }

    private fun openShortcutDestination(destination: AppShortcutDestination) = when (destination) {
        AppShortcutDestination.CHATS -> coordinator.selectTab(AppTab.CHATS)
        AppShortcutDestination.MAP -> coordinator.selectTab(AppTab.MAP)
        AppShortcutDestination.RADIO_STATUS -> coordinator.navigateToSettings(SettingsDestination.Device.DeviceInfo)
    }

    private suspend fun handleChannel(channel: MeshCoreDeepLink.Channel) {
        when (val action = ChatLinkRouter.routeChannel(channel, lookups.existingChannelSecretHexes())) {
            is ChannelLinkRoute.OpenChannel -> {
                val ref = lookups.channelIdForSecretHex(action.channel.id)?.let(ChannelRef::ById)
                    ?: ChannelRef.BySecret(action.channel.id)
                coordinator.navigateToChannel(ref)
            }
            is ChannelLinkRoute.ConfirmJoinChannel -> coordinator.stageChannelLink(action.channel)
        }
    }
}

enum class AppShortcutDestination(private val host: String) {
    CHATS("chats"),

    MAP("map"),

    RADIO_STATUS("status"),
    ;

    companion object {
        fun parse(url: String): AppShortcutDestination? {
            if (url.substringBefore("://", missingDelimiterValue = "") != MeshCoreUrlParser.SCHEME) return null
            val rest = url.substringAfter("://")
            if (rest.contains('?')) return null
            val host = rest.substringBefore('/')
            return entries.firstOrNull { it.host == host }
        }
    }
}

sealed interface ContactLinkRoute {
    data object Ignore : ContactLinkRoute

    data class OpenContactDetail(val contact: MeshCoreDeepLink.Contact) : ContactLinkRoute

    data class ConfirmAddContact(val contact: MeshCoreDeepLink.Contact) : ContactLinkRoute
}

sealed interface ChannelLinkRoute {
    data class OpenChannel(val channel: MeshCoreDeepLink.Channel) : ChannelLinkRoute

    data class ConfirmJoinChannel(val channel: MeshCoreDeepLink.Channel) : ChannelLinkRoute
}

object ChatLinkRouter {
    fun routeContact(
        contact: MeshCoreDeepLink.Contact,
        ownPublicKey: ByteArray?,
        existingContactKeyHexes: Set<String>,
    ): ContactLinkRoute {
        val keyHex = contact.publicKey.toUppercaseHex()
        if (ownPublicKey != null &&
            (
                keyHex == ownPublicKey.toUppercaseHex() ||
                    VContactIdentity.isVContact(contact.publicKey, ownPublicKey)
                )
        ) {
            return ContactLinkRoute.Ignore
        }
        return if (keyHex in existingContactKeyHexes) {
            ContactLinkRoute.OpenContactDetail(contact)
        } else {
            ContactLinkRoute.ConfirmAddContact(contact)
        }
    }

    fun routeChannel(channel: MeshCoreDeepLink.Channel, existingChannelSecretHexes: Set<String>): ChannelLinkRoute =
        if (channel.id in existingChannelSecretHexes) {
            ChannelLinkRoute.OpenChannel(channel)
        } else {
            ChannelLinkRoute.ConfirmJoinChannel(channel)
        }
}
