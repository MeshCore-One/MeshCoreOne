package one.meshcore.chat.ui

import android.content.Context
import androidx.compose.runtime.Immutable
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.battery.OCVPreset
import one.meshcore.channel.ChannelInfoController
import one.meshcore.channel.ChannelInfoDependenciesFactory
import one.meshcore.channel.ChannelService
import one.meshcore.channel.channelDisplayName
import one.meshcore.chat.ActiveConversationSink
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatCoordinatorRegistry
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.ChatThreadStore
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.IncomingMessageEvent
import one.meshcore.chat.InlineImageDimensionsStore
import one.meshcore.chat.MessageStatusEvent
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.chat.liveMessageStatusEvents
import one.meshcore.chat.reactions.EmojiCatalog
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.chat.reactions.RecentEmojisStore
import one.meshcore.chat.translation.MessageLanguageCache
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.core.resources.R
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.FrequentEmojis
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.RadioActionsPort
import one.meshcore.di.RecentEmojis
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapSnapshotStore
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.ContactRef
import one.meshcore.notification.NotificationActiveConversationSink
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.consumeQuickReplyDraft
import one.meshcore.notification.notificationKey
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.rust.RustHostServices
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.ChatDisplayPreferences
import one.meshcore.settings.ChatDisplayPreferencesStore
import one.meshcore.settings.TranslationTargetPreferences
import one.meshcore.settings.TranslationTargetPreferencesStore
import one.meshcore.ui.ChatDestination
import one.meshcore.ui.formatTemplate
import one.meshcore.urlsafety.MalwareDomainFilter

@Immutable
data class ChatThreadDisplayConfig(
    val isDark: Boolean = false,
    val mapBasemapIsDark: Boolean = false,
    val directPathLabel: String = "",
    val floodPathLabel: String = "",
    val unknownSenderLabel: String = "",
)

data class ChatThreadLiveStores(
    val registry: (Uuid) -> ChatCoordinatorRegistry? = { null },
    val store: (Uuid) -> ChatThreadStore? = { null },
    val draftEditors: () -> ChatDraftEditors? = { null },
    val contactStore: () -> ContactStore? = { null },
    val mapSnapshotStore: () -> MapSnapshotStore? = { null },
    val inlineImageDimensions: () -> InlineImageDimensionsStore? = { null },
    val linkPreviewCache: () -> LinkPreviewCache? = { null },
    val malwareFilter: () -> MalwareDomainFilter? = { null },
    val discoveredRepeaters: suspend (Uuid) -> List<DiscoveredNodeRecord> = { emptyList() },
    val reactionDetailsStore: () -> ReactionStore? = { null },
    val loadEmojiCatalog: suspend () -> EmojiCatalog = { EmojiCatalog(emptyMap()) },
    val recentEmojisStore: RecentEmojisStore = RecentEmojisStore(),
    val frequentEmojisStore: RecentEmojisStore = RecentEmojisStore(
        maxRecent = RecentEmojisStore.MAX_FREQUENT,
        prefsKey = RecentEmojisStore.FREQUENT_PREFS_KEY,
        emptyFallback = emptyList(),
    ),
)

data class ChatThreadRadioPorts(
    val servicesForRadio: (Uuid) -> RustHostServices? = { null },
    val localNodeNameState: StateFlow<String?> = DEFAULT_STRING_STATE,
    val defaultFloodScopeNameState: StateFlow<String?> = DEFAULT_STRING_STATE,
    val selfPublicKey: () -> ByteArray? = { null },
    val deviceHashSize: () -> Int? = { null },
    val nodeCoordinate: () -> LatLng? = { null },
    val locationService: () -> LocationService? = { null },
    val displayPreferences: StateFlow<ChatDisplayPreferences> = DEFAULT_DISPLAY_PREFS,
    val setPixelPaintShowsGrid: (Boolean) -> Unit = {},
    val networkOffline: StateFlow<Boolean> = DEFAULT_OFFLINE_STATE,
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val translationTargetPreferences: TranslationTargetPreferencesStore? = null,
    val languageCache: MessageLanguageCache? = null,
    val contactListInvalidations: Flow<Unit> = emptyFlow(),
    val appBackground: Flow<Unit> = emptyFlow(),
    val activeConversation: ActiveConversationSink = ActiveConversationSink.NONE,
    val consumeQuickReplyDraft: suspend (ChatConversationID, () -> Boolean) -> String? = { _, _ -> null },
    val onConversationsChanged: suspend () -> Unit = {},
    val channelInfoDependencies: (Uuid) -> ChannelInfoController.Dependencies? = { null },
    val offlineChannelService: (suspend () -> ChannelService?)? = null,
    val incomingEventsFor: suspend (Uuid) -> Flow<IncomingMessageEvent> = { emptyFlow() },
    val statusEventsFor: (Uuid) -> Flow<MessageStatusEvent> = { emptyFlow() },
    val quickRepliesStore: QuickRepliesStore? = null,
    val battery: StateFlow<BatteryInfo?> = DEFAULT_BATTERY_STATE,
    val batteryOcvArray: StateFlow<List<Int>> = DEFAULT_OCV_STATE,
) {
    fun localNodeNameForRadio(radioID: Uuid): String? =
        localNodeNameState.value.takeIf { servicesForRadio(radioID) != null }

    fun defaultFloodScopeNameForRadio(radioID: Uuid): String? =
        defaultFloodScopeNameState.value.takeIf { servicesForRadio(radioID) != null }
}

@Inject
class ChatThreadStoreCollaborators(
    val activePartition: ActivePartitionTracker,
    val contactStore: ContactStore,
    val conversationListStore: ConversationListStore,
    val draftEditors: ChatDraftEditors,
    val inlineImageDimensionsStore: InlineImageDimensionsStore,
    val linkPreviewCache: Lazy<LinkPreviewCache>,
    val malwareDomainFilter: Lazy<MalwareDomainFilter>,
    val mapSnapshotStore: Lazy<MapSnapshotStore>,
    val discoveredNodeStore: DiscoveredNodeStore,
    val reactionStore: ReactionStore,
    val emojiCatalogRepository: EmojiCatalogRepository,
    @param:RecentEmojis val recentEmojisStore: RecentEmojisStore,
    @param:FrequentEmojis val frequentEmojisStore: RecentEmojisStore,
) {
    fun toLiveStores(): ChatThreadLiveStores = ChatThreadLiveStores(
        registry = { radioID -> activePartition.threadCoordinatorRegistry(radioID) },
        store = { radioID -> activePartition.threadChatStore(radioID) },
        draftEditors = { draftEditors },
        contactStore = { contactStore },
        mapSnapshotStore = { mapSnapshotStore.value },
        inlineImageDimensions = { inlineImageDimensionsStore },
        linkPreviewCache = { linkPreviewCache.value },
        malwareFilter = { malwareDomainFilter.value },
        discoveredRepeaters = { targetRadio ->
            discoveredNodeStore.list(targetRadio).filter { it.contactType == ContactType.REPEATER }
        },
        reactionDetailsStore = { reactionStore },
        loadEmojiCatalog = emojiCatalogRepository::load,
        recentEmojisStore = recentEmojisStore,
        frequentEmojisStore = frequentEmojisStore,
    )
}

@Inject
class ChatThreadRadioCollaborators(
    @param:AppCoroutineScope val appScope: CoroutineScope,
    val activeSession: ActiveSessionProvider,
    val runtimeChannels: AppRuntimeChannels,
    val radioActionsPort: RadioActionsPort,
    val activeDeviceSettings: ActiveDeviceSettings,
    val platformPorts: HostTransportCapabilities,
    val notificationCoordinator: NotificationCoordinator,
    val chatDisplayPreferences: ChatDisplayPreferencesStore,
    val translationTargetPreferences: TranslationTargetPreferencesStore,
    val mapDisplayPreferences: MapDisplayPreferencesStore,
    val listInvalidationBus: ListInvalidationBus,
    val channelInfoDependenciesFactory: ChannelInfoDependenciesFactory,
    val appState: AppSessionCoordinator,
    val quickRepliesStore: QuickRepliesStore,
    val languageCache: MessageLanguageCache = MessageLanguageCache(),
) {
    private val activeConversationSink = NotificationActiveConversationSink(notificationCoordinator, appScope)

    private fun servicesForRadio(radioID: Uuid): RustHostServices? = activeSession.services?.takeIf {
        it.activeRadioId == radioID
    }

    fun toRadioPorts(): ChatThreadRadioPorts = ChatThreadRadioPorts(
        servicesForRadio = ::servicesForRadio,
        localNodeNameState = runtimeChannels.localNodeName,
        defaultFloodScopeNameState = runtimeChannels.connectedDefaultFloodScopeName,
        selfPublicKey = { runtimeChannels.selfPublicKeyBytes.value },
        deviceHashSize = { activeDeviceSettings.routingHopBytes() },
        nodeCoordinate = {
            activeDeviceSettings.location
                ?.takeIf { it.hasLocation }
                ?.let { LatLng(it.latitude, it.longitude) }
        },
        locationService = { platformPorts.locationService },
        displayPreferences = chatDisplayPreferences.state,
        setPixelPaintShowsGrid = chatDisplayPreferences::setPixelPaintShowsGrid,
        networkOffline = platformPorts.isOfflineFlow,
        mapDisplayPreferences = mapDisplayPreferences,
        translationTargetPreferences = translationTargetPreferences,
        languageCache = languageCache,
        contactListInvalidations = listInvalidationBus.invalidations,
        appBackground = runtimeChannels.appBackgroundEvents,
        activeConversation = activeConversationSink,
        consumeQuickReplyDraft = { conversationID, acceptsDraft ->
            notificationCoordinator.consumeQuickReplyDraft(conversationID.notificationKey(), acceptsDraft)
        },
        onConversationsChanged = {
            radioActionsPort.refreshUnread()
            listInvalidationBus.notifyChanged()
        },
        channelInfoDependencies = channelInfoDependenciesFactory::buildForRadio,
        offlineChannelService = { channelInfoDependenciesFactory.offlineChannelService() },
        incomingEventsFor = { radioID ->
            servicesForRadio(radioID)?.incomingEvents ?: emptyFlow()
        },
        statusEventsFor = { radioID ->
            liveMessageStatusEvents { servicesForRadio(radioID)?.messageService }
        },
        quickRepliesStore = quickRepliesStore,
        battery = appState.battery,
        batteryOcvArray = appState.batteryOcvArray,
    )
}

internal suspend fun resolveChatDestination(
    route: ChatRoute,
    appContext: Context,
    contactStore: ContactStore,
    conversationListStore: ConversationListStore,
    activeRadioId: Uuid?,
): ChatDestination? {
    val radioId = activeRadioId ?: return null
    return when (route) {
        is ChatRoute.Direct -> {
            val contact = when (val ref = route.contact) {
                is ContactRef.ById -> contactStore.fetchContact(ref.id)
                is ContactRef.ByPublicKey -> decodeHex(ref.publicKeyHex)?.let { key ->
                    contactStore.fetchContact(radioId, key)
                }
            }?.takeIf { it.radioID == radioId } ?: return null
            val title = contact.nickname?.takeIf { it.isNotBlank() } ?: contact.name
            ChatDestination(ChatConversationID.dm(contact.radioID, contact.id), title, contact)
        }
        is ChatRoute.Channel -> {
            val channel = when (val ref = route.channel) {
                is ChannelRef.ById -> conversationListStore.fetchChannelById(ref.id)
                is ChannelRef.BySecret -> conversationListStore.fetchChannels(radioId)
                    .firstOrNull { it.secret.toUppercaseHex().equals(ref.secretHex, ignoreCase = true) }
                is ChannelRef.BySlot -> conversationListStore.fetchChannels(radioId)
                    .firstOrNull { it.slotIndex == ref.slotIndex }
            }?.takeIf { it.radioID == radioId } ?: return null
            val unnamedTemplate = appContext.getString(R.string.chats_channel_default_name)
            val title = channelDisplayName(channel.name, channel.slotIndex) { index ->
                formatTemplate(unnamedTemplate, listOf(index))
            }
            ChatDestination(
                ChatConversationID.channel(channel.radioID, channel.id),
                title,
                contact = null,
                channel = channel,
            )
        }
        is ChatRoute.Room -> null
    }
}

private val DEFAULT_STRING_STATE: StateFlow<String?> = MutableStateFlow(null)
private val DEFAULT_DISPLAY_PREFS: StateFlow<ChatDisplayPreferences> = MutableStateFlow(ChatDisplayPreferences())
private val DEFAULT_OFFLINE_STATE: StateFlow<Boolean> = MutableStateFlow(false)
internal val DEFAULT_TRANSLATION_PREFS: StateFlow<TranslationTargetPreferences> =
    MutableStateFlow(TranslationTargetPreferences())
private val DEFAULT_BATTERY_STATE: StateFlow<BatteryInfo?> = MutableStateFlow(null)
private val DEFAULT_OCV_STATE: StateFlow<List<Int>> = MutableStateFlow(OCVPreset.LI_ION.ocvArray)
