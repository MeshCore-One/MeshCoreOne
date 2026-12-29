package one.meshcore.navigation

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import one.meshcore.backup.ContactDto
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.NodeAuthPurpose
import one.meshcore.textrules.TextRulesPreference
import java.security.MessageDigest

enum class AppTab(val index: Int) {
    CHATS(0),
    NODES(1),
    MAP(2),
    TOOLS(3),
    SETTINGS(4),
    ;

    val showsConnectionIndicator: Boolean
        get() = this == CHATS || this == NODES || this == MAP

    val testTag: String
        get() = "tab_${name.lowercase()}"

    companion object {
        fun fromIndex(index: Int): AppTab = entries.firstOrNull { it.index == index } ?: CHATS
    }
}

@Immutable
@Serializable
sealed interface ContactRef {
    val routeKey: String

    val idOrNull: Uuid?
        get() = (this as? ById)?.id

    @Immutable
    @Serializable
    @SerialName("id")
    data class ById(val id: Uuid) : ContactRef {
        override val routeKey: String get() = "id:${id.value}"
    }

    @Immutable
    @Serializable
    @SerialName("public-key")
    data class ByPublicKey(val publicKeyHex: String) : ContactRef {
        init {
            require(publicKeyHex.isNotEmpty()) { "ContactRef.ByPublicKey must not be empty" }
        }

        override val routeKey: String get() = "pk:${publicKeyHex.uppercase()}"

        companion object {
            fun fromBytes(publicKey: ByteArray): ByPublicKey = ByPublicKey(publicKey.toUppercaseHex())
        }
    }

    companion object {
        fun byId(id: Uuid): ContactRef = ById(id)

        fun byPublicKey(publicKey: ByteArray): ContactRef = ByPublicKey.fromBytes(publicKey)

        fun byPublicKeyHex(publicKeyHex: String): ContactRef = ByPublicKey(publicKeyHex.uppercase())
    }
}

@Immutable
@Serializable
sealed interface ChannelRef {
    val routeKey: String

    val idOrNull: Uuid?
        get() = (this as? ById)?.id

    val isPersistable: Boolean
        get() = this !is BySecret

    @Immutable
    @Serializable
    @SerialName("id")
    data class ById(val id: Uuid) : ChannelRef {
        override val routeKey: String get() = "id:${id.value}"
    }

    @Immutable
    @Serializable
    @SerialName("secret")
    data class BySecret(val secretHex: String) : ChannelRef {
        init {
            require(secretHex.isNotEmpty()) { "ChannelRef.BySecret must not be empty" }
        }

        override val routeKey: String get() = "secret:${secretHex.uppercase()}"

        override fun toString(): String = "ChannelRef.BySecret([REDACTED])"

        companion object {
            fun fromBytes(secret: ByteArray): BySecret = BySecret(secret.toUppercaseHex())
        }
    }

    @Immutable
    @Serializable
    @SerialName("slot")
    data class BySlot(val slotIndex: Int) : ChannelRef {
        override val routeKey: String get() = "slot:$slotIndex"
    }

    companion object {
        fun byId(id: Uuid): ChannelRef = ById(id)

        fun bySecret(secret: ByteArray): ChannelRef = BySecret.fromBytes(secret)

        fun bySecretHex(secretHex: String): ChannelRef = BySecret(secretHex.uppercase())

        fun bySlot(slotIndex: Int): ChannelRef = BySlot(slotIndex)
    }
}

@Immutable
@Serializable
sealed interface ChatRoute {
    val conversationId: String

    val displayTitle: String?

    @Serializable
    @SerialName("direct")
    data class Direct(val contact: ContactRef, override val displayTitle: String? = null) : ChatRoute {
        override val conversationId: String get() = "direct:${contact.routeKey}"
    }

    @Serializable
    @SerialName("channel")
    data class Channel(val channel: ChannelRef, override val displayTitle: String? = null) : ChatRoute {
        override val conversationId: String get() = "channel:${channel.routeKey}"
    }

    @Serializable
    @SerialName("room")
    data class Room(
        val sessionId: String,
        override val displayTitle: String? = null,
        val isConnected: Boolean = true,
    ) : ChatRoute {
        override val conversationId: String get() = "room:$sessionId"
    }
}

fun ChatRoute.navigationIdentity(): ChatRoute = when (this) {
    is ChatRoute.Direct -> copy(displayTitle = null)
    is ChatRoute.Channel -> copy(displayTitle = null)
    is ChatRoute.Room -> copy(displayTitle = null, isConnected = true)
}

enum class MessageTargetKind(val raw: String) {
    CONTACT("contact"),
    CHANNEL("channel"),
    ;

    companion object {
        fun fromRaw(raw: String): MessageTargetKind? = entries.firstOrNull { it.raw == raw }
    }
}

fun formatCompositeId(radioId: Uuid, kind: MessageTargetKind, keyHex: String): String =
    "${radioId.value}$COMPOSITE_ID_SEPARATOR${kind.raw}$COMPOSITE_ID_SEPARATOR$keyHex"

fun parseCompositeId(id: String): Triple<Uuid, MessageTargetKind, String>? {
    val first = id.indexOf(COMPOSITE_ID_SEPARATOR).takeIf { it > 0 } ?: return null
    val second = id.indexOf(COMPOSITE_ID_SEPARATOR, startIndex = first + 1).takeIf { it > first + 1 } ?: return null
    val kind = MessageTargetKind.fromRaw(id.substring(first + 1, second)) ?: return null
    val keyHex = id.substring(second + 1).takeIf { it.isNotEmpty() } ?: return null
    val radioPart = id.substring(0, first)
    if (!COMPOSITE_RADIO_ID.matches(radioPart)) return null
    return Triple(Uuid.normalized(radioPart), kind, keyHex)
}

fun Uuid.rfc4122Bytes(): ByteArray {
    val hex = value.replace("-", "")
    require(hex.length == UUID_HEX_LENGTH) { "Uuid is not 16 bytes: $value" }
    return ByteArray(UUID_BYTE_COUNT) { index ->
        hex.substring(index * HEX_CHARS_PER_BYTE, index * HEX_CHARS_PER_BYTE + HEX_CHARS_PER_BYTE)
            .toInt(HEX_RADIX)
            .toByte()
    }
}

val COMPOSITE_RADIO_ID = Regex(
    "^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$",
)

private const val COMPOSITE_ID_SEPARATOR = '/'
private const val UUID_HEX_LENGTH = 32
private const val UUID_BYTE_COUNT = 16
private const val HEX_CHARS_PER_BYTE = 2
private const val HEX_RADIX = 16

@Immutable
@Serializable
sealed interface NavKey {
    val hidesNavigationBar: Boolean
        get() = when (this) {
            is TabRoot, MapFocus -> false
            is ChatDetail,
            is ContactDetail,
            is SavedHistory,
            Discovery,
            BlockedContacts,
            Watchlist,
            is ToolDetail,
            is SettingDetail,
            -> true
        }

    @Serializable
    @SerialName("tab-root")
    data class TabRoot(val tab: AppTab) : NavKey

    @Serializable
    @SerialName("chat-detail")
    data class ChatDetail(val route: ChatRoute) : NavKey

    @Serializable
    @SerialName("contact-detail")
    data class ContactDetail(val contact: ContactRef, val fromDirectChat: Boolean = false) : NavKey

    @Serializable
    @SerialName("discovery")
    data object Discovery : NavKey

    @Serializable
    @SerialName("blocked-contacts")
    data object BlockedContacts : NavKey

    @Serializable
    @SerialName("watchlist")
    data object Watchlist : NavKey

    @Serializable
    @SerialName("saved-history")
    data class SavedHistory(val contact: ContactRef, val fromDirectChat: Boolean = false) : NavKey

    @Serializable
    @SerialName("tool-detail")
    data class ToolDetail(val tool: ToolSelection) : NavKey

    @Serializable
    @SerialName("setting-detail")
    data class SettingDetail(val setting: SettingsDestination) : NavKey

    @Serializable
    @SerialName("map-focus")
    data object MapFocus : NavKey
}

data class SendAdvertShortcutSpec(val shortcutId: String, val flood: Boolean, val url: String)

const val SEND_ADVERT_SHORTCUT_ID_PREFIX: String = "send-advert-"

const val SEND_ADVERT_ZERO_HOP_URL: String = "meshcore://advert?reach=zeroHop"

const val SEND_ADVERT_FLOOD_URL: String = "meshcore://advert?reach=flood"

sealed interface SendAdvertShortcutOutcome {
    data object Sent : SendAdvertShortcutOutcome
    data object NotConnected : SendAdvertShortcutOutcome
    data object Failed : SendAdvertShortcutOutcome
}

fun sendAdvertShortcutSpecs(): List<SendAdvertShortcutSpec> = listOf(
    SendAdvertShortcutSpec(
        shortcutId = SEND_ADVERT_SHORTCUT_ID_PREFIX + "zero-hop",
        flood = false,
        url = SEND_ADVERT_ZERO_HOP_URL,
    ),
    SendAdvertShortcutSpec(
        shortcutId = SEND_ADVERT_SHORTCUT_ID_PREFIX + "flood",
        flood = true,
        url = SEND_ADVERT_FLOOD_URL,
    ),
)

enum class ToolSelection {
    TRACE_PATH,
    LINE_OF_SIGHT,
    RX_LOG,
    LIVE_MAP,
    NOISE_FLOOR,
    NODE_DISCOVERY,
    CLI,
    ;

    val requiresRadio: Boolean
        get() = this != LINE_OF_SIGHT

    val prefersCollapsedSidebar: Boolean
        get() = this == LINE_OF_SIGHT || this == TRACE_PATH || this == LIVE_MAP
}

@Immutable
@Serializable
sealed interface SettingsDestination {
    val storageKey: String
    val requiresDevice: Boolean
    val backParent: SettingsDestination?

    fun backParent(isDeviceConnected: Boolean): SettingsDestination? {
        var parent = backParent
        while (parent != null && !isDeviceConnected && parent.requiresDevice) {
            parent = parent.backParent
        }
        return parent
    }

    fun navigationChain(isDeviceConnected: Boolean = true): List<SettingsDestination> {
        val chain = mutableListOf<SettingsDestination>()
        var current: SettingsDestination? = this
        while (current != null) {
            chain.add(current)
            current = current.backParent(isDeviceConnected)
        }
        return chain.asReversed()
    }

    @Immutable
    @Serializable
    sealed interface Device : SettingsDestination {
        override val requiresDevice: Boolean get() = true
        override val backParent: SettingsDestination? get() = null

        @Serializable
        @SerialName("DEVICE_INFO")
        data object DeviceInfo : Device {
            override val storageKey: String = "DEVICE_INFO"
        }

        @Serializable
        @SerialName("PUBLIC_KEY")
        data object PublicKey : Device {
            override val storageKey: String = "PUBLIC_KEY"
            override val backParent: SettingsDestination = DeviceInfo
        }

        @Serializable
        @SerialName("RADIO")
        data object Radio : Device {
            override val storageKey: String = "RADIO"
        }

        @Serializable
        @SerialName("PRESET_LOCATION")
        data object PresetLocation : Device {
            override val storageKey: String = "PRESET_LOCATION"
            override val backParent: SettingsDestination = Radio
        }

        @Serializable
        @SerialName("LOCATION")
        data object Location : Device {
            override val storageKey: String = "LOCATION"
        }

        @Serializable
        @SerialName("CONNECTION")
        data object Connection : Device {
            override val storageKey: String = "CONNECTION"
        }

        @Serializable
        @SerialName("BLUETOOTH_LINK")
        data object BluetoothLink : Device {
            override val storageKey: String = "BLUETOOTH_LINK"
            override val backParent: SettingsDestination = Connection
        }

        @Serializable
        @SerialName("WIFI_LINK")
        data object WifiLink : Device {
            override val storageKey: String = "WIFI_LINK"
            override val backParent: SettingsDestination = Connection
        }

        @Serializable
        @SerialName("ADVANCED")
        data object Advanced : Device {
            override val storageKey: String = "ADVANCED"
        }

        @Serializable
        @SerialName("CONFIG_EXPORT")
        data object ConfigExport : Device {
            override val storageKey: String = "CONFIG_EXPORT"
            override val backParent: SettingsDestination = Advanced
        }

        @Serializable
        @SerialName("CONFIG_IMPORT")
        data object ConfigImport : Device {
            override val storageKey: String = "CONFIG_IMPORT"
            override val requiresDevice: Boolean = false
            override val backParent: SettingsDestination = Advanced
        }

        @Serializable
        @SerialName("REGION_MANAGEMENT")
        data object RegionManagement : Device {
            override val storageKey: String = "REGION_MANAGEMENT"
            override val backParent: SettingsDestination = Advanced
        }

        @Serializable
        @SerialName("TELEMETRY")
        data object Telemetry : Device {
            override val storageKey: String = "TELEMETRY"
            override val backParent: SettingsDestination = Advanced
        }

        @Serializable
        @SerialName("TELEMETRY_SHARING")
        data class TelemetrySharing(val contactId: String) : Device {
            override val storageKey: String = "$TELEMETRY_SHARING_KEY_PREFIX$contactId"
            override val backParent: SettingsDestination = Telemetry
        }

        @Serializable
        @SerialName("REMOTE_CLI_CONTACTS")
        data object RemoteCliContacts : Device {
            override val storageKey: String = "REMOTE_CLI_CONTACTS"
            override val backParent: SettingsDestination = Advanced
        }

        @Serializable
        @SerialName("DANGER_ZONE")
        data object DangerZone : Device {
            override val storageKey: String = "DANGER_ZONE"
            override val backParent: SettingsDestination = Advanced
        }
    }

    @Immutable
    @Serializable
    sealed interface Preferences : SettingsDestination {
        override val requiresDevice: Boolean get() = false
        override val backParent: SettingsDestination? get() = null

        @Serializable
        @SerialName("NOTIFICATIONS")
        data object Notifications : Preferences {
            override val storageKey: String = "NOTIFICATIONS"
        }

        @Serializable
        @SerialName("CHATS")
        data object Chats : Preferences {
            override val storageKey: String = "CHATS"
        }

        @Serializable
        @SerialName("QUICK_REPLIES")
        data object QuickReplies : Preferences {
            override val storageKey: String = "QUICK_REPLIES"
            override val backParent: SettingsDestination = Chats
        }

        @Serializable
        @SerialName("APPEARANCE")
        data object Appearance : Preferences {
            override val storageKey: String = "APPEARANCE"
        }

        @Serializable
        @SerialName("LANGUAGE")
        data object Language : Preferences {
            override val storageKey: String = "LANGUAGE"
        }

        @Serializable
        @SerialName("MAPS")
        data object Maps : Preferences {
            override val storageKey: String = "MAPS"
        }

        @Serializable
        @SerialName("OFFLINE_MAPS")
        data object OfflineMaps : Preferences {
            override val storageKey: String = "OFFLINE_MAPS"
            override val backParent: SettingsDestination = Maps
        }
    }

    @Immutable
    @Serializable
    sealed interface Filtering : SettingsDestination {
        override val requiresDevice: Boolean get() = false
        override val backParent: SettingsDestination? get() = BlocksAndFilters

        @Serializable
        @SerialName("BLOCKS_AND_FILTERS")
        data object BlocksAndFilters : Filtering {
            override val storageKey: String = "BLOCKS_AND_FILTERS"
            override val backParent: SettingsDestination? = null
        }

        @Serializable
        @SerialName("RECENTLY_BLOCKED")
        data object RecentlyBlocked : Filtering {
            override val storageKey: String = "RECENTLY_BLOCKED"
        }

        @Serializable
        @SerialName("TEXT_RULES")
        data class TextRules(val kind: TextRulesPreference.Kind) : Filtering {
            override val storageKey: String
                get() = when (kind) {
                    TextRulesPreference.Kind.PUBLIC_CHANNEL -> "TEXT_RULE_PUBLIC_CHANNELS"
                    TextRulesPreference.Kind.HASHTAG_CHANNEL -> "TEXT_RULE_HASHTAG_CHANNELS"
                    TextRulesPreference.Kind.PRIVATE_CHANNEL -> "TEXT_RULE_PRIVATE_CHANNELS"
                    TextRulesPreference.Kind.DIRECT_MESSAGE -> "TEXT_RULE_DIRECT_MESSAGES"
                    TextRulesPreference.Kind.ROOM -> "TEXT_RULE_ROOMS"
                }
        }

        @Serializable
        @SerialName("BLOCKED_CONTACTS")
        data object BlockedContacts : Filtering {
            override val storageKey: String = "BLOCKED_CONTACTS"
        }

        @Serializable
        @SerialName("BLOCKED_CHANNEL_SENDERS")
        data object BlockedChannelSenders : Filtering {
            override val storageKey: String = "BLOCKED_CHANNEL_SENDERS"
        }
    }

    @Immutable
    @Serializable
    sealed interface App : SettingsDestination {
        override val requiresDevice: Boolean get() = false
        override val backParent: SettingsDestination? get() = null

        @Serializable
        @SerialName("BACKUP")
        data object Backup : App {
            override val storageKey: String = "BACKUP"
        }

        @Serializable
        @SerialName("SUPPORT")
        data object Support : App {
            override val storageKey: String = "SUPPORT"
        }

        @Serializable
        @SerialName("FEEDBACK")
        data object Feedback : App {
            override val storageKey: String = "FEEDBACK"
        }

        @Serializable
        @SerialName("DIAGNOSTICS")
        data object Diagnostics : App {
            override val storageKey: String = "DIAGNOSTICS"
            override val backParent: SettingsDestination = Feedback
        }
    }

    companion object {
        val entries: List<SettingsDestination> by lazy {
            listOf(
                Device.DeviceInfo,
                Device.PublicKey,
                Device.Radio,
                Device.PresetLocation,
                Device.Location,
                Device.Connection,
                Device.BluetoothLink,
                Device.WifiLink,
                Device.Advanced,
                Device.ConfigExport,
                Device.ConfigImport,
                Device.RegionManagement,
                Device.Telemetry,
                Device.RemoteCliContacts,
                Device.DangerZone,
                Preferences.Notifications,
                Preferences.Chats,
                Preferences.QuickReplies,
                Filtering.BlocksAndFilters,
                Filtering.RecentlyBlocked,
            ) + TextRulesPreference.Kind.entries.map { Filtering.TextRules(it) } + listOf(
                Filtering.BlockedContacts,
                Filtering.BlockedChannelSenders,
                Preferences.Appearance,
                Preferences.Maps,
                Preferences.OfflineMaps,
                Preferences.Language,
                App.Backup,
                App.Support,
                App.Feedback,
                App.Diagnostics,
            )
        }

        private const val TELEMETRY_SHARING_KEY_PREFIX = "TELEMETRY_SHARING:"

        private val byStorageKey: Map<String, SettingsDestination> by lazy {
            entries.associateBy { it.storageKey }
        }

        fun fromStorageKey(key: String): SettingsDestination? {
            if (key.startsWith(TELEMETRY_SHARING_KEY_PREFIX)) {
                val contactId = key.removePrefix(TELEMETRY_SHARING_KEY_PREFIX)
                if (contactId.isNotEmpty()) return Device.TelemetrySharing(contactId)
            }
            return byStorageKey[key]
        }
    }
}

fun shellTabNavStack(
    tab: AppTab,
    stack: List<NavKey>,
    showToolDetail: Boolean = true,
    showSettingDetail: Boolean = true,
    showWatchlistDetail: Boolean = false,
): List<NavKey> {
    val pushed = when (tab) {
        AppTab.CHATS -> stack.filter { it !is NavKey.TabRoot }
        AppTab.NODES -> {
            val base = stack.filter { it !is NavKey.TabRoot }
            if (showWatchlistDetail && base.isEmpty()) listOf(NavKey.Watchlist) else base
        }
        AppTab.TOOLS -> if (showToolDetail) stack.filterIsInstance<NavKey.ToolDetail>() else emptyList()
        AppTab.SETTINGS -> if (showSettingDetail) stack.filterIsInstance<NavKey.SettingDetail>() else emptyList()
        AppTab.MAP -> stack.filterIsInstance<NavKey.MapFocus>()
    }
    return listOf(NavKey.TabRoot(tab)) + pushed
}

fun NavKey.displayContentKey(tab: AppTab): String = when (this) {
    is NavKey.TabRoot -> displayContent(DISPLAY_CONTENT_ROOT, tab.name)
    is NavKey.ToolDetail -> displayContent(DISPLAY_CONTENT_TOOL, tab.name, tool.name)
    is NavKey.SettingDetail -> displayContent(DISPLAY_CONTENT_SETTING, tab.name, setting.storageKey)
    is NavKey.ChatDetail -> displayContent(
        DISPLAY_CONTENT_CHAT,
        tab.name,
        route.navigationIdentity().conversationId,
    )
    is NavKey.ContactDetail -> displayContent(
        DISPLAY_CONTENT_CONTACT,
        tab.name,
        contact.routeKey,
        fromDirectChat.toString(),
    )
    NavKey.Discovery -> displayContent(DISPLAY_CONTENT_MARKER, tab.name, DISPLAY_MARKER_DISCOVERY)
    NavKey.BlockedContacts -> displayContent(DISPLAY_CONTENT_MARKER, tab.name, DISPLAY_MARKER_BLOCKED)
    NavKey.Watchlist -> displayContent(DISPLAY_CONTENT_MARKER, tab.name, DISPLAY_MARKER_WATCHLIST)
    is NavKey.SavedHistory -> displayContent(
        DISPLAY_CONTENT_MARKER,
        tab.name,
        DISPLAY_MARKER_SAVED_HISTORY,
        contact.routeKey,
        fromDirectChat.toString(),
    )
    NavKey.MapFocus -> displayContent(DISPLAY_CONTENT_MARKER, tab.name, DISPLAY_MARKER_MAP_FOCUS)
}

fun displayContentTab(contentKey: Any?): AppTab? {
    val raw = contentKey as? String ?: return null
    val tabName = raw.substringAfter(DISPLAY_CONTENT_SEPARATOR).substringBefore(DISPLAY_CONTENT_SEPARATOR)
    return AppTab.entries.firstOrNull { it.name == tabName }
}

private fun displayContent(kind: String, vararg parts: String): String =
    (listOf(kind) + parts).joinToString(DISPLAY_CONTENT_SEPARATOR)

private const val DISPLAY_CONTENT_SEPARATOR = "|"
private const val DISPLAY_CONTENT_ROOT = "root"
private const val DISPLAY_CONTENT_CHAT = "chat"
private const val DISPLAY_CONTENT_CONTACT = "contact"
private const val DISPLAY_CONTENT_MARKER = "marker"
private const val DISPLAY_CONTENT_TOOL = "tool"
private const val DISPLAY_CONTENT_SETTING = "setting"
private const val DISPLAY_MARKER_DISCOVERY = "discovery"
private const val DISPLAY_MARKER_BLOCKED = "blocked"
private const val DISPLAY_MARKER_WATCHLIST = "watchlist"
private const val DISPLAY_MARKER_SAVED_HISTORY = "saved-history"
private const val DISPLAY_MARKER_MAP_FOCUS = "map-focus"

enum class SendMessageShortcutDialog {
    None,
    TooLong,
    InvalidRecipient,
    NotConnected,
}

@Immutable
sealed interface ShellModalRoute {
    val dismissOnRadioTeardown: Boolean
    val isPersisted: Boolean
    val modalContentKey: String
    val backParent: ShellModalRoute? get() = null
}

@Immutable
sealed interface ShellSheetRoute : ShellModalRoute {
    data object ShareMyContact : ShellSheetRoute {
        override val dismissOnRadioTeardown: Boolean get() = true
        override val isPersisted: Boolean get() = true
        override val modalContentKey: String get() = "modal:sheet:share-my-contact"
    }

    data class ShareContact(val contact: ContactDto) : ShellSheetRoute {
        override val dismissOnRadioTeardown: Boolean get() = true
        override val isPersisted: Boolean get() = false
        override val modalContentKey: String get() = "modal:sheet:share-contact:${contact.id.value}"
    }

    @Immutable
    data class ConfirmAddContact(val contact: MeshCoreDeepLink.Contact) : ShellSheetRoute {
        override val dismissOnRadioTeardown: Boolean get() = true
        override val isPersisted: Boolean get() = false
        override val modalContentKey: String get() = "modal:sheet:confirm-add:${contact.publicKey.toUppercaseHex()}"
    }

    @Immutable
    data class JoinChannelLink(val channel: MeshCoreDeepLink.Channel) : ShellSheetRoute {
        override val dismissOnRadioTeardown: Boolean get() = true
        override val isPersisted: Boolean get() = false
        override val modalContentKey: String get() = "modal:sheet:join-channel:${channel.id}"
    }

    data class JoinHashtagFromMessage(val rawChannelName: String) : ShellSheetRoute {
        override val dismissOnRadioTeardown: Boolean get() = true
        override val isPersisted: Boolean get() = true
        override val modalContentKey: String get() = "modal:sheet:join-hashtag:$rawChannelName"
    }

    @Immutable
    data class MentionPicker(val name: String, val matches: List<ContactDto>, val isSelfMention: Boolean) :
        ShellSheetRoute {
        override val dismissOnRadioTeardown: Boolean get() = true
        override val isPersisted: Boolean get() = false
        override val modalContentKey: String get() = "modal:sheet:mention:$name"
    }

    data object ConnectRadio : ShellSheetRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val isPersisted: Boolean get() = true
        override val modalContentKey: String get() = "modal:sheet:connect-radio"
    }

    data class ShareTextPicker(val text: String) : ShellSheetRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val isPersisted: Boolean get() = false
        override val modalContentKey: String get() = "modal:sheet:share-text:${stableModalTextKey(text)}"
    }
}

@Immutable
sealed interface ShellDialogRoute : ShellModalRoute {
    override val isPersisted: Boolean get() = false

    @Immutable
    data class SendMessageConfirm(val request: MeshCoreDeepLink.SendMessage) : ShellDialogRoute {
        override val dismissOnRadioTeardown: Boolean get() = true
        override val modalContentKey: String
            get() = "modal:dialog:send-message-confirm:${request.kind.name}:${request.targetId}:" +
                stableModalTextKey(request.text)
    }

    data class SendMessageResult(val dialog: SendMessageShortcutDialog) : ShellDialogRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val modalContentKey: String get() = "modal:dialog:send-message-result:${dialog.name}"
    }

    @Immutable
    data class SendAdvertConfirm(val request: MeshCoreDeepLink.SendAdvert) : ShellDialogRoute {
        override val dismissOnRadioTeardown: Boolean get() = true
        override val modalContentKey: String get() = "modal:dialog:send-advert-confirm:${request.flood}"
    }

    data class SendAdvertResult(val outcome: SendAdvertShortcutOutcome) : ShellDialogRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val modalContentKey: String get() = "modal:dialog:send-advert-result:${outcome::class.simpleName}"
    }
}

// Store only scalar IDs on overlay routes; never put ContactDto or secrets in saved nav state.
@Immutable
@Serializable
sealed interface ShellOverlayRoute : ShellModalRoute {
    override val dismissOnRadioTeardown: Boolean get() = true
    override val isPersisted: Boolean get() = true
    val overlayKeySuffix: String
    override val modalContentKey: String get() = "modal:$overlayKeySuffix"

    @Serializable
    @SerialName("underlying-shell")
    data object UnderlyingShell : ShellOverlayRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "underlying-shell"
    }

    @Serializable
    @SerialName("channel-options")
    data object ChannelOptions : ShellOverlayRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "channel-options"
    }

    @Serializable
    @SerialName("add-contact")
    data object AddContact : ShellOverlayRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val overlayKeySuffix: String get() = "add-contact"
    }

    @Serializable
    @SerialName("scan-contact")
    data object ScanContact : ShellOverlayRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val backParent: ShellOverlayRoute get() = AddContact
        override val overlayKeySuffix: String get() = "scan-contact"
    }

    @Serializable
    @SerialName("edit-path")
    data class EditPath(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "edit-path:$contactId"
    }

    @Serializable
    @SerialName("node-auth")
    data class NodeAuth(
        val contactId: String,
        val role: RemoteNodeRole,
        val purpose: NodeAuthPurpose = NodeAuthPurpose.JOIN,
    ) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "node-auth:$contactId:${role.name}:${purpose.name}"
    }

    @Serializable
    @SerialName("room-auth")
    data class RoomAuth(val sessionId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "room-auth:$sessionId"
    }

    @Serializable
    @SerialName("node-status")
    data class NodeStatus(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "node-status:$contactId"
    }

    @Serializable
    @SerialName("telemetry-history")
    data class TelemetryHistory(val contactId: String, val kindName: String = "OVERVIEW") : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "telemetry-history:$contactId:$kindName"
    }

    @Serializable
    @SerialName("node-telemetry")
    data class NodeTelemetry(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "node-telemetry:$contactId"
    }

    @Serializable
    @SerialName("node-cli")
    data class NodeCli(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "node-cli:$contactId"
    }

    @Serializable
    @SerialName("remote-cli")
    data class RemoteCli(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "remote-cli:$contactId"
    }

    @Serializable
    @SerialName("node-settings")
    data class NodeSettings(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "node-settings:$contactId"
    }

    @Serializable
    @SerialName("sensor-settings")
    data class SensorSettings(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "sensor-settings:$contactId"
    }

    @Serializable
    @SerialName("room-status")
    data class RoomStatus(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "room-status:$contactId"
    }

    @Serializable
    @SerialName("room-settings")
    data class RoomSettings(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "room-settings:$contactId"
    }

    @Serializable
    @SerialName("room-conversation")
    data class RoomConversation(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "room-conversation:$contactId"
    }

    @Serializable
    @SerialName("contact-map")
    data class ContactMap(val contactId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "contact-map:$contactId"
    }

    @Serializable
    @SerialName("room-info")
    data class RoomInfo(val sessionId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "room-info:$sessionId"
    }

    @Serializable
    @SerialName("channel-info")
    data class ChannelInfo(val channel: ChannelRef) : ShellOverlayRoute {
        override val isPersisted: Boolean get() = channel.isPersistable
        override val overlayKeySuffix: String get() = "channel-info:${channel.routeKey}"
    }

    @Serializable
    @SerialName("region-management")
    data object RegionManagement : ShellOverlayRoute {
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "region-management"
    }

    @Serializable
    @SerialName("device-telemetry-history")
    data object DeviceTelemetryHistory : ShellOverlayRoute {
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "device-telemetry-history"
    }

    @Serializable
    @SerialName("node-location-fix")
    data class NodeLocationFix(val latitude: Double, val longitude: Double, val label: String) : ShellOverlayRoute {
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "node-location-fix:$latitude:$longitude:$label"
    }

    @Serializable
    @SerialName("neighbor-snr-chart")
    data class NeighborSnrChart(val contactId: String, val neighborName: String, val prefixHex: String) :
        ShellOverlayRoute {
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "neighbor-snr-chart:$contactId:$prefixHex"
    }

    @Serializable
    @SerialName("saved-paths-list")
    data object SavedPathsList : ShellOverlayRoute {
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "saved-paths-list"
    }

    @Serializable
    @SerialName("saved-path-detail")
    data class SavedPathDetail(val pathId: String) : ShellOverlayRoute {
        override val overlayKeySuffix: String get() = "saved-path-detail:$pathId"
    }

    @Serializable
    @SerialName("device-identity")
    data class DeviceIdentity(val modeName: String) : ShellOverlayRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "device-identity:$modeName"
    }

    @Serializable
    @SerialName("backup-import")
    data object BackupImport : ShellOverlayRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String get() = "backup-import"
    }

    @Serializable
    @SerialName("offline-region-picker")
    data class OfflineRegionPicker(
        val centerLat: Double,
        val centerLon: Double,
        val spanLatDeg: Double,
        val spanLonDeg: Double,
    ) : ShellOverlayRoute {
        override val dismissOnRadioTeardown: Boolean get() = false
        override val isPersisted: Boolean get() = false
        override val overlayKeySuffix: String
            get() = "offline-region-picker:$centerLat:$centerLon:$spanLatDeg:$spanLonDeg"
    }
}

private fun stableModalTextKey(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).toUppercaseHex()
