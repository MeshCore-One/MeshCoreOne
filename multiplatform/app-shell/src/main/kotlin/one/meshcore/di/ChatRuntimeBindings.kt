package one.meshcore.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import one.meshcore.billing.EntitlementStore
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatPreviewPrewarmer
import one.meshcore.chat.ChatTimelinePrimer
import one.meshcore.chat.EnvInputs
import one.meshcore.chat.InlineImageDimensionsStore
import one.meshcore.chat.InlineImagePrefetcher
import one.meshcore.chat.MessagePathLabels
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.contact.ContactStore
import one.meshcore.core.resources.R
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.resolveMapIsDark
import one.meshcore.notification.ActiveConversationState
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.ChatDisplayPreferences
import one.meshcore.settings.ChatDisplayPreferencesStore
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.theme.AppearancePreferencesStore
import one.meshcore.theme.ThemeAccess
import one.meshcore.theme.ThemeRegistry
import one.meshcore.theme.resolveAppIsDark

@ContributesTo(AppScope::class)
interface ChatRuntimeBindings {
    @Provides
    @SingleIn(AppScope::class)
    fun provideChatPreviewPrewarmer(
        activePartition: ActivePartitionTracker,
        linkPreviewCache: Lazy<LinkPreviewCache>,
        inlineImageDimensionsStore: InlineImageDimensionsStore,
        chatDisplayPreferences: ChatDisplayPreferencesStore,
    ): ChatPreviewPrewarmer = ChatPreviewPrewarmer(
        store = { activePartition.currentRadioId()?.let(activePartition::threadChatStore) },
        radioId = { activePartition.currentRadioId() },
        prefetcher = { InlineImagePrefetcher(linkPreviewCache.value, inlineImageDimensionsStore) },
        previewsEnabled = { chatDisplayPreferences.state.value.linkPreviewsEnabled },
        shouldAutoResolve = { isChannel ->
            val prefs = chatDisplayPreferences.state.value
            if (isChannel) prefs.linkPreviewsAutoResolveChannels else prefs.linkPreviewsAutoResolveDM
        },
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideChatTimelinePrimer(
        appContext: Context,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeConversation: ActiveConversationState,
        activeSession: ActiveSessionProvider,
        channels: AppRuntimeChannels,
        prewarmer: ChatPreviewPrewarmer,
        envProvider: SharedChatEnvironmentHelper,
    ): ChatTimelinePrimer = ChatTimelinePrimer(
        hooks = ChatTimelinePrimer.Hooks(
            registry = { activePartition.currentRadioId()?.let(activePartition::threadCoordinatorRegistry) },
            store = { activePartition.currentRadioId()?.let(activePartition::threadChatStore) },
            isConversationActive = { id ->
                when (val key = id.conversation) {
                    is ChatConversationID.ConversationKey.Dm ->
                        activeConversation.activeContactID() == key.contactID
                    is ChatConversationID.ConversationKey.Channel -> {
                        val open = activeConversation.activeChannel()
                        open != null && open.radioID == id.radioID && open.channelID == key.channelID
                    }
                }
            },
            warmPreviews = { prewarmer.prewarm(it) },
            loadContacts = { radio -> loadContacts(contactStore, radio) },
            envInputs = { envProvider.primeEnvInputs(channels.localNodeName.value.orEmpty()) },
            unknownLabel = { appContext.getString(R.string.chats_message_sender_unknown) },
        ),
    )
}

@Inject
@SingleIn(AppScope::class)
class SharedChatEnvironmentHelper(
    private val appContext: Context,
    private val chatDisplayPreferences: ChatDisplayPreferencesStore,
    private val appearancePreferences: AppearancePreferencesStore,
    private val mapDisplayPreferences: MapDisplayPreferencesStore,
    private val entitlementStore: EntitlementStore,
    private val ports: HostTransportCapabilities,
) {
    suspend fun primeEnvInputs(currentUserName: String): EnvInputs {
        val prefs = chatDisplayPreferences.state.value
        val themeId = ThemeAccess.resolveAccessibleThemeId(
            appearancePreferences.selectedThemeId.value,
            entitlementStore,
            billingEnabled = ports.isBillingEnabled,
        )
        val theme = ThemeRegistry.byId(themeId)
        val chromeIsDark = resolveAppIsDark(
            appearancePreferences.colorScheme.value,
            ports.isDarkAppearancePreferred(),
            theme.forceDark,
        )
        return resolveChatPrimeEnvInputs(
            prefs = prefs,
            currentUserName = currentUserName,
            chromeIsDark = chromeIsDark,
            mapPreference = mapDisplayPreferences.mapColorScheme.value,
            isOffline = ports.isNetworkOffline(),
            string = { appContext.getString(it) },
        )
    }
}

internal suspend fun resolveChatPrimeEnvInputs(
    prefs: ChatDisplayPreferences,
    currentUserName: String,
    chromeIsDark: Boolean,
    mapPreference: AppColorSchemePreference,
    isOffline: Boolean,
    string: suspend (Int) -> String,
): EnvInputs = EnvInputs(
    currentUserName = currentUserName,
    showIncomingSendTime = prefs.showIncomingSendTime,
    autoPlayGIFs = prefs.autoPlayGIFs,
    previewsEnabled = prefs.linkPreviewsEnabled,
    showMapPreviews = prefs.showMapPreviewThumbnails,
    isDark = chromeIsDark,
    mapBasemapIsDark = resolveMapIsDark(mapPreference, chromeIsDark),
    isOffline = isOffline,
    showIncomingHopCount = prefs.showIncomingHopCount,
    showIncomingRegion = prefs.showIncomingRegion,
    showIncomingHeardCount = prefs.showIncomingHeardCount,
    incomingPathLabels = if (prefs.showIncomingPath) {
        MessagePathLabels(
            direct = string(R.string.chats_message_path_direct),
            flood = string(R.string.chats_message_path_flood),
        )
    } else {
        null
    },
)
