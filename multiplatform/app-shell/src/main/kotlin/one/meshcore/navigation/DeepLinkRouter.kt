package one.meshcore.navigation

import one.meshcore.chat.text.HashtagDeeplink
import one.meshcore.model.toUppercaseHex

interface DeepLinkLookups {
    suspend fun ownPublicKey(): ByteArray?

    suspend fun existingContactKeyHexes(): Set<String>

    suspend fun existingChannelSecretHexes(): Set<String>

    suspend fun contactIdForPublicKeyHex(publicKeyHex: String): String? = null

    suspend fun channelIdForSecretHex(secretHex: String): String? = null

    suspend fun channelIdForName(fullChannelName: String): String? = null
}

class DeepLinkRouter(private val coordinator: NavigationCoordinator, private val lookups: DeepLinkLookups) {
    suspend fun route(url: String): Boolean {
        if (routeParsedLinks(url)) return true
        if (routeStagedActions(url)) return true
        return false
    }

    private suspend fun routeParsedLinks(url: String): Boolean {
        suspend fun map(): Boolean? {
            val parsed = MeshCoreUrlParser.parseMapUrl(url) ?: return null
            coordinator.navigateToMap(parsed.latitude, parsed.longitude)
            return true
        }
        suspend fun contact(): Boolean? {
            val parsed = MeshCoreUrlParser.parseContactUrl(url) ?: return null
            handleContact(parsed)
            return true
        }
        suspend fun channel(): Boolean? {
            val parsed = MeshCoreUrlParser.parseChannelUrl(url) ?: return null
            handleChannel(parsed)
            return true
        }
        return map() ?: contact() ?: channel() ?: false
    }

    private suspend fun routeStagedActions(url: String): Boolean {
        suspend fun send(): Boolean? {
            val parsed = MeshCoreUrlParser.parseSendMessageUrl(url) ?: return null
            coordinator.stageSendMessage(parsed)
            return true
        }
        suspend fun advert(): Boolean? {
            val parsed = MeshCoreUrlParser.parseSendAdvertUrl(url) ?: return null
            coordinator.stageSendAdvert(parsed)
            return true
        }
        suspend fun hashtag(): Boolean? {
            val rawName = HashtagDeeplink.channelNameFromUrl(url) ?: return null
            handleHashtag(rawName)
            return true
        }
        fun shortcut(): Boolean? {
            val destination = AppShortcutDestination.parse(url) ?: return null
            openShortcutDestination(destination)
            return true
        }
        return send() ?: advert() ?: hashtag() ?: shortcut() ?: false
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
                val localId = lookups.contactIdForPublicKeyHex(keyHex) ?: keyHex
                coordinator.navigateToContactDetail(localId)
            }
            is ContactLinkRoute.ConfirmAddContact -> coordinator.stageContactLink(action.contact)
        }
    }

    private suspend fun handleHashtag(rawChannelName: String) {
        val fullName = HashtagDeeplink.fullChannelName(rawChannelName) ?: return
        val localId = lookups.channelIdForName(fullName)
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
                val localId = lookups.channelIdForSecretHex(action.channel.id) ?: action.channel.id
                coordinator.navigateToChannel(localId)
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
        if (ownPublicKey != null && keyHex == ownPublicKey.toUppercaseHex()) return ContactLinkRoute.Ignore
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
