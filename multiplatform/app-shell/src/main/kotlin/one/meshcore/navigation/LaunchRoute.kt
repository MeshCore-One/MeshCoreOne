package one.meshcore.navigation

import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.contact.displayName
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex
import one.meshcore.remotenode.NodeAuthPurpose
import one.meshcore.ui.contactNodeAuthRoute
import one.meshcore.ui.contactTelemetryRoute
import java.text.Normalizer
import java.util.Locale

sealed interface LaunchRoute {
    enum class ContactAction {
        ADMIN,
        TELEMETRY,
        JOIN_ROOM,
    }

    data class Tab(val tab: AppTab) : LaunchRoute

    data class Channel(val query: String) : LaunchRoute

    data class DirectMessage(val query: String) : LaunchRoute

    data class Room(val query: String) : LaunchRoute

    data object Discovery : LaunchRoute

    data object Watchlist : LaunchRoute

    data class Contact(val query: String, val typeFilter: ContactType? = null, val action: ContactAction? = null) :
        LaunchRoute

    data class MapCoordinate(val latitude: Double, val longitude: Double) : LaunchRoute

    data class Tool(val tool: ToolSelection) : LaunchRoute

    data class Setting(val destination: SettingsDestination) : LaunchRoute

    companion object {
        private const val PATH_SEPARATOR = '/'
        private const val COORDINATE_SEPARATOR = ','
        private const val HASHTAG_PREFIX = "#"
        private const val MIN_CHANNEL_SLOT = 0
        private const val MAX_CHANNEL_SLOT = 255
        private const val MIN_LATITUDE = -90.0
        private const val MAX_LATITUDE = 90.0
        private const val MIN_LONGITUDE = -180.0
        private const val MAX_LONGITUDE = 180.0
        private const val TWO_SEGMENTS = 2
        private const val THREE_SEGMENTS = 3
        private const val FOUR_SEGMENTS = 4
        private val COMBINING_MARKS = Regex("\\p{Mn}+")

        private val TOOLS_BY_SLUG: Map<String, ToolSelection> = mapOf(
            "trace-path" to ToolSelection.TRACE_PATH,
            "trace" to ToolSelection.TRACE_PATH,
            "line-of-sight" to ToolSelection.LINE_OF_SIGHT,
            "los" to ToolSelection.LINE_OF_SIGHT,
            "rx-log" to ToolSelection.RX_LOG,
            "live-map" to ToolSelection.LIVE_MAP,
            "noise-floor" to ToolSelection.NOISE_FLOOR,
            "node-discovery" to ToolSelection.NODE_DISCOVERY,
            "cli" to ToolSelection.CLI,
        )

        private val SETTINGS_BY_SLUG: Map<String, SettingsDestination> = mapOf(
            "device-info" to SettingsDestination.Device.DeviceInfo,
            "radio" to SettingsDestination.Device.Radio,
            "location" to SettingsDestination.Device.Location,
            "connection" to SettingsDestination.Device.Connection,
            "advanced" to SettingsDestination.Device.Advanced,
            "notifications" to SettingsDestination.Preferences.Notifications,
            "chats" to SettingsDestination.Preferences.Chats,
            "blocks-and-filters" to SettingsDestination.Filtering.BlocksAndFilters,
            "blocks" to SettingsDestination.Filtering.BlocksAndFilters,
            "appearance" to SettingsDestination.Preferences.Appearance,
            "maps" to SettingsDestination.Preferences.Maps,
            "language" to SettingsDestination.Preferences.Language,
            "backup" to SettingsDestination.App.Backup,
            "support" to SettingsDestination.App.Support,
            "feedback" to SettingsDestination.App.Feedback,
        )

        private val CONTACT_ACTIONS_BY_SLUG: Map<String, ContactAction> = mapOf(
            "admin" to ContactAction.ADMIN,
            "telemetry" to ContactAction.TELEMETRY,
            "join" to ContactAction.JOIN_ROOM,
        )

        fun parse(routeString: String?): LaunchRoute? {
            val trimmed = routeString?.trim()?.trim(PATH_SEPARATOR).orEmpty()
            if (trimmed.isEmpty()) return null
            val segments = trimmed.split(PATH_SEPARATOR).map(String::trim).filter(String::isNotEmpty)
            val root = segments.firstOrNull()?.lowercase(Locale.ROOT) ?: return null
            return when (root) {
                "chats" -> parseChatsRoute(segments)
                "nodes", "contacts" -> parseNodesRoute(segments)
                "repeater-admin" -> segments.takeIf { it.size == TWO_SEGMENTS }?.let {
                    Contact(query = it[1], typeFilter = ContactType.REPEATER, action = ContactAction.ADMIN)
                }
                "map" -> parseMapRoute(segments)
                "tools" -> parseToolsRoute(segments)
                "settings" -> parseSettingsRoute(segments)
                else -> null
            }
        }

        fun matchChannel(query: String, channels: List<ChannelDto>): ChannelDto? {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return null
            val slotIndex = trimmed.toIntOrNull()?.takeIf { it in MIN_CHANNEL_SLOT..MAX_CHANNEL_SLOT }
            val bySlot = slotIndex?.let { slot -> channels.firstOrNull { it.slotIndex == slot } }
            val normalizedQuery = normalizeName(trimmed, stripLeadingHashtag = true)
            return bySlot ?: normalizedQuery.takeIf(String::isNotEmpty)?.let { needle ->
                channels.firstOrNull { normalizeName(it.name, stripLeadingHashtag = true) == needle }
                    ?: channels.firstOrNull { normalizeName(it.name, stripLeadingHashtag = true).startsWith(needle) }
                    ?: channels.firstOrNull { normalizeName(it.name, stripLeadingHashtag = true).contains(needle) }
            }
        }

        fun matchContact(query: String, typeFilter: ContactType?, contacts: List<ContactDto>): ContactDto? {
            val trimmed = query.trim()
            val eligible = contacts.filterNot { it.isVirtualLocalCli }
            val pool = if (typeFilter != null) eligible.filter { it.type == typeFilter } else eligible
            if (trimmed.isEmpty() || pool.isEmpty()) return null
            val needle = normalizeName(trimmed, stripLeadingHashtag = false)
            val hexQuery = trimmed.lowercase(Locale.ROOT)
            return pool.firstOrNull { contactMatches(it, needle) { value, q -> value == q } }
                ?: pool.firstOrNull { contactMatches(it, needle) { value, q -> value.startsWith(q) } }
                ?: pool.firstOrNull { it.publicKey.toLowercaseHex().startsWith(hexQuery) }
                ?: pool.firstOrNull { contactMatches(it, needle) { value, q -> value.contains(q) } }
        }

        fun matchRoomSession(query: String, sessions: List<RemoteNodeSessionDto>): RemoteNodeSessionDto? {
            val trimmed = query.trim()
            val rooms = sessions.filter { it.role == RemoteNodeRole.ROOM_SERVER }
            if (trimmed.isEmpty() || rooms.isEmpty()) return null
            val needle = normalizeName(trimmed, stripLeadingHashtag = false)
            val hexQuery = trimmed.lowercase(Locale.ROOT)
            return rooms.firstOrNull { normalizeName(it.name, stripLeadingHashtag = false) == needle }
                ?: rooms.firstOrNull { normalizeName(it.name, stripLeadingHashtag = false).startsWith(needle) }
                ?: rooms.firstOrNull { it.publicKey.toLowercaseHex().startsWith(hexQuery) }
                ?: rooms.firstOrNull { normalizeName(it.name, stripLeadingHashtag = false).contains(needle) }
        }

        private fun parseChatsRoute(segments: List<String>): LaunchRoute? = when {
            segments.size == 1 -> Tab(AppTab.CHATS)
            segments.size != THREE_SEGMENTS -> null
            else -> when (segments[1].lowercase(Locale.ROOT)) {
                "channel" -> Channel(segments[2])
                "dm", "direct" -> DirectMessage(segments[2])
                "room" -> Room(segments[2])
                else -> null
            }
        }

        private fun parseNodesRoute(segments: List<String>): LaunchRoute? = when (segments.size) {
            1 -> Tab(AppTab.NODES)
            TWO_SEGMENTS -> when (segments[1].lowercase(Locale.ROOT)) {
                "discovery" -> Discovery
                "watchlist" -> Watchlist
                else -> null
            }
            THREE_SEGMENTS, FOUR_SEGMENTS -> parseNodeContactRoute(segments)
            else -> null
        }

        private fun parseNodeContactRoute(segments: List<String>): LaunchRoute? {
            val sub = segments[1].lowercase(Locale.ROOT)
            val typeFilter = when (sub) {
                "contact" -> null
                "repeater" -> ContactType.REPEATER
                "room" -> ContactType.ROOM
                "sensor" -> ContactType.SENSOR
                else -> return null
            }
            if (segments.size == THREE_SEGMENTS) {
                return Contact(query = segments[2], typeFilter = typeFilter, action = null)
            }
            val action = CONTACT_ACTIONS_BY_SLUG[segments[THREE_SEGMENTS].lowercase(Locale.ROOT)] ?: return null
            val resolvedFilter = if (action == ContactAction.JOIN_ROOM) typeFilter ?: ContactType.ROOM else typeFilter
            return Contact(query = segments[2], typeFilter = resolvedFilter, action = action)
        }

        private fun parseMapRoute(segments: List<String>): LaunchRoute? {
            if (segments.size == 1) return Tab(AppTab.MAP)
            if (segments.size != TWO_SEGMENTS) return null
            val parts = segments[1].split(COORDINATE_SEPARATOR)
            if (parts.size != TWO_SEGMENTS) return null
            val latitude = parts[0].trim().toDoubleOrNull()
            val longitude = parts[1].trim().toDoubleOrNull()
            return if (latitude != null && longitude != null && isValidCoordinate(latitude, longitude)) {
                MapCoordinate(latitude = latitude, longitude = longitude)
            } else {
                null
            }
        }

        private fun parseToolsRoute(segments: List<String>): LaunchRoute? = when (segments.size) {
            1 -> Tab(AppTab.TOOLS)
            TWO_SEGMENTS -> TOOLS_BY_SLUG[segments[1].lowercase(Locale.ROOT)]?.let(::Tool)
            else -> null
        }

        private fun parseSettingsRoute(segments: List<String>): LaunchRoute? = when (segments.size) {
            1 -> Tab(AppTab.SETTINGS)
            TWO_SEGMENTS -> SETTINGS_BY_SLUG[segments[1].lowercase(Locale.ROOT)]?.let(::Setting)
            else -> null
        }

        private fun isValidCoordinate(latitude: Double, longitude: Double): Boolean = latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in MIN_LATITUDE..MAX_LATITUDE &&
            longitude in MIN_LONGITUDE..MAX_LONGITUDE

        private fun contactMatches(
            contact: ContactDto,
            needle: String,
            predicate: (String, String) -> Boolean,
        ): Boolean = predicate(normalizeName(contact.displayName, stripLeadingHashtag = false), needle) ||
            predicate(normalizeName(contact.name, stripLeadingHashtag = false), needle)

        private fun normalizeName(value: String, stripLeadingHashtag: Boolean): String {
            val trimmed = value.trim()
            val withoutHash = if (stripLeadingHashtag && trimmed.startsWith(HASHTAG_PREFIX)) {
                trimmed.removePrefix(HASHTAG_PREFIX)
            } else {
                trimmed
            }
            val decomposed = Normalizer.normalize(withoutHash, Normalizer.Form.NFD)
            return COMBINING_MARKS.replace(decomposed, "").lowercase(Locale.ROOT)
        }
    }
}

suspend fun NavigationCoordinator.applyLaunchRoute(
    route: LaunchRoute,
    activeRadioId: Uuid?,
    fetchChannels: suspend (Uuid) -> List<ChannelDto> = { emptyList() },
    fetchContacts: suspend (Uuid) -> List<ContactDto> = { emptyList() },
    fetchRoomSessions: suspend (Uuid) -> List<RemoteNodeSessionDto> = { emptyList() },
    isDeviceConnected: Boolean = true,
    onWarning: (String) -> Unit = {},
) {
    dismissOverlays()
    when (route) {
        is LaunchRoute.Tab -> selectTab(route.tab)
        LaunchRoute.Discovery -> navigateToDiscovery()
        LaunchRoute.Watchlist -> applyWatchlistRoute(activeRadioId, onWarning)
        is LaunchRoute.MapCoordinate -> navigateToMap(route.latitude, route.longitude)
        is LaunchRoute.Tool -> {
            selectTool(route.tool)
            selectTab(AppTab.TOOLS)
        }
        is LaunchRoute.Setting -> navigateToSettings(route.destination, isDeviceConnected = isDeviceConnected)
        is LaunchRoute.Channel -> applyChannelRoute(route.query, fetchChannels, activeRadioId, onWarning)
        is LaunchRoute.DirectMessage -> applyDirectMessageRoute(route.query, fetchContacts, activeRadioId, onWarning)
        is LaunchRoute.Room -> applyRoomRoute(route.query, fetchRoomSessions, fetchContacts, activeRadioId, onWarning)
        is LaunchRoute.Contact -> applyContactRoute(route, fetchContacts, activeRadioId, onWarning)
    }
}

private fun NavigationCoordinator.applyWatchlistRoute(activeRadioId: Uuid?, onWarning: (String) -> Unit) {
    if (activeRadioId == null) {
        navigateToContacts()
        onWarning("Launch route watchlist skipped: no active radioID")
        return
    }
    navigateToWatchlist()
}

private suspend fun NavigationCoordinator.applyChannelRoute(
    query: String,
    fetchChannels: suspend (Uuid) -> List<ChannelDto>,
    activeRadioId: Uuid?,
    onWarning: (String) -> Unit,
) {
    if (activeRadioId == null) {
        selectTab(AppTab.CHATS)
        onWarning("Launch route channel '$query' skipped: no active radioID")
        return
    }
    val channels = fetchChannels(activeRadioId)
    val channel = LaunchRoute.matchChannel(query, channels)
    if (channel == null) {
        selectTab(AppTab.CHATS)
        onWarning("Launch route channel '$query' not found among ${channels.size} channels")
        return
    }
    navigateToChannel(channel.id, displayTitle = channel.name)
}

private suspend fun NavigationCoordinator.applyDirectMessageRoute(
    query: String,
    fetchContacts: suspend (Uuid) -> List<ContactDto>,
    activeRadioId: Uuid?,
    onWarning: (String) -> Unit,
) {
    if (activeRadioId == null) {
        selectTab(AppTab.CHATS)
        onWarning("Launch route DM '$query' skipped: no active radioID")
        return
    }
    val contacts = fetchContacts(activeRadioId)
    val contact = LaunchRoute.matchContact(query, ContactType.CHAT, contacts)
        ?: LaunchRoute.matchContact(query, null, contacts)
    if (contact == null) {
        selectTab(AppTab.CHATS)
        onWarning("Launch route DM '$query' not found among ${contacts.size} contacts")
        return
    }
    navigateToChat(contact.id, displayTitle = contact.displayName)
}

private suspend fun NavigationCoordinator.applyRoomRoute(
    query: String,
    fetchRoomSessions: suspend (Uuid) -> List<RemoteNodeSessionDto>,
    fetchContacts: suspend (Uuid) -> List<ContactDto>,
    activeRadioId: Uuid?,
    onWarning: (String) -> Unit,
) {
    if (activeRadioId == null) {
        selectTab(AppTab.CHATS)
        onWarning("Launch route room '$query' skipped: no active radioID")
        return
    }
    val sessions = fetchRoomSessions(activeRadioId)
    val session = LaunchRoute.matchRoomSession(query, sessions)
    if (session != null) {
        navigateToRoom(session.id.value, displayTitle = session.name, isConnected = session.isConnected)
        return
    }
    val contacts = fetchContacts(activeRadioId)
    val roomContact = LaunchRoute.matchContact(query, ContactType.ROOM, contacts)
    if (roomContact == null) {
        selectTab(AppTab.CHATS)
        onWarning("Launch route room '$query' not found")
        return
    }
    navigateToContactDetail(roomContact.id)
    contactNodeAuthRoute(roomContact, NodeAuthPurpose.JOIN)?.let(::presentOverlay)
}

private suspend fun NavigationCoordinator.applyContactRoute(
    route: LaunchRoute.Contact,
    fetchContacts: suspend (Uuid) -> List<ContactDto>,
    activeRadioId: Uuid?,
    onWarning: (String) -> Unit,
) {
    if (activeRadioId == null) {
        navigateToContacts()
        onWarning("Launch route contact '${route.query}' skipped: no active radioID")
        return
    }
    val contacts = fetchContacts(activeRadioId)
    val contact = LaunchRoute.matchContact(route.query, route.typeFilter, contacts)
    if (contact == null) {
        navigateToContacts()
        onWarning("Launch route contact '${route.query}' not found among ${contacts.size} contacts")
        return
    }
    navigateToContactDetail(contact.id)
    contactActionOverlay(contact, route.action)?.let(::presentOverlay)
}

private fun contactActionOverlay(contact: ContactDto, action: LaunchRoute.ContactAction?): ShellOverlayRoute? =
    when (action) {
        LaunchRoute.ContactAction.ADMIN -> contactNodeAuthRoute(contact, NodeAuthPurpose.MANAGE)
        LaunchRoute.ContactAction.TELEMETRY -> contactTelemetryRoute(contact)
        LaunchRoute.ContactAction.JOIN_ROOM -> contactNodeAuthRoute(contact, NodeAuthPurpose.JOIN)
        null -> null
    }
