package one.meshcore.di

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Binds
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Multibinds
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import one.meshcore.backup.DeviceDto
import one.meshcore.billing.EntitlementStore
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.DraftStore
import one.meshcore.chat.FileInlineImageDimensionsPersister
import one.meshcore.chat.InlineImageDimensionsStore
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.chat.linkpreview.LinkPreviewSettings
import one.meshcore.chat.linkpreview.PreviewImageProcessor
import one.meshcore.chat.linkpreview.createLinkPreviewCache
import one.meshcore.chat.linkpreview.defaultMalwareDomainFilter
import one.meshcore.chat.reactions.ReactionStore
import one.meshcore.chat.reactions.RecentEmojisStore
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.BleScanController
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.DeviceSyncListener
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.map.ElevationService
import one.meshcore.map.LocationService
import one.meshcore.map.createElevationService
import one.meshcore.model.Uuid
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.PendingExternalUrl
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.navigation.SendMessageShortcutOutcome
import one.meshcore.network.SharedHttpClient
import one.meshcore.notification.PlatformNotificationPoster
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.prefs.DataStorePreferencesStore
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.NodeSnapshotStore
import one.meshcore.remotenode.RemoteAdminTargetStore
import one.meshcore.room.RoomMembershipStore
import one.meshcore.rust.RustIdentityKeyGenerator
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.stores.RustBlockedChannelSenderStore
import one.meshcore.rust.stores.RustContactStore
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.rust.stores.RustDebugLogStore
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.stores.RustDiscoveredNodeStore
import one.meshcore.rust.stores.RustLinkPreviewStore
import one.meshcore.rust.stores.RustMeshNodeDirectoryStore
import one.meshcore.rust.stores.RustNodeSnapshotStore
import one.meshcore.rust.stores.RustReactionStore
import one.meshcore.rust.stores.RustRemoteAdminTargetStore
import one.meshcore.rust.stores.RustRoomMembershipStore
import one.meshcore.rust.stores.RustRxLogStore
import one.meshcore.rust.stores.RustSavedTracePathStore
import one.meshcore.rust.stores.RustTextRulesRepository
import one.meshcore.rust.stores.RustUnreadCountsStore
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.ChatDisplayPreferencesStore
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogLevel
import one.meshcore.settings.DebugLogSource
import one.meshcore.settings.DebugLogStore
import one.meshcore.settings.IdentityKeyGenerator
import one.meshcore.settings.LogRedaction
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.PlatformDiagnostics
import one.meshcore.settings.TranslationTargetPreferencesStore
import one.meshcore.tools.RxLogStore
import one.meshcore.tools.ServiceToolsCliLocalBridge
import one.meshcore.tools.SessionToolWorkspace
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.transport.MeshLink
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WakefulScheduler
import one.meshcore.urlsafety.MalwareDomainFilter
import one.meshcore.whatsnew.WhatsNewStore
import java.io.File
import kotlin.time.Duration

@ContributesTo(AppScope::class)
interface JvmAppBindings {
    @Multibinds(allowEmpty = true)
    val sessionToolWorkspaces: Set<SessionToolWorkspace>

    @Multibinds(allowEmpty = true)
    val deviceSyncListeners: Set<DeviceSyncListener>

    @Binds
    fun bindActiveSessionProvider(impl: MutableActiveSessionProvider): ActiveSessionProvider

    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @MainDispatcher
    fun provideMainDispatcher(): CoroutineDispatcher = Dispatchers.Main.immediate

    @Provides
    @DefaultDispatcher
    fun provideDefaultDispatcher(): CoroutineDispatcher = Dispatchers.Default

    @Provides
    @SingleIn(AppScope::class)
    @ConnectionDispatcher
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun provideConnectionDispatcher(): CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

    @Provides
    @SingleIn(AppScope::class)
    @AppCoroutineScope
    fun provideAppCoroutineScope(
        @MainDispatcher mainDispatcher: CoroutineDispatcher,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): CoroutineScope {
        val appJob = SupervisorJob()
        val errorLogScope = CoroutineScope(SupervisorJob(appJob) + ioDispatcher)
        val loggingHandler = createUncaughtScopeExceptionHandler(
            scopeLabel = "AppCoroutineScope",
            errorLogScope = errorLogScope,
        )
        return CoroutineScope(appJob + mainDispatcher + loggingHandler)
    }

    @Provides
    @SingleIn(AppScope::class)
    @ConnectionCoroutineScope
    fun provideConnectionCoroutineScope(
        @AppCoroutineScope appScope: CoroutineScope,
        @ConnectionDispatcher connectionDispatcher: CoroutineDispatcher,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): CoroutineScope {
        val parentJob = appScope.coroutineContext.job
        val errorLogScope = CoroutineScope(SupervisorJob(parentJob) + ioDispatcher)
        val loggingHandler = createUncaughtScopeExceptionHandler(
            scopeLabel = "ConnectionCoroutineScope",
            errorLogScope = errorLogScope,
        )
        return CoroutineScope(SupervisorJob(parentJob) + connectionDispatcher + loggingHandler)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideAppClock(): AppClock = object : AppClock {
        override fun nowEpochMillis(): Long = System.currentTimeMillis()
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideSharedHttpClient(@AppCoroutineScope scope: CoroutineScope): SharedHttpClient =
        SharedHttpClient().also { client ->
            scope.coroutineContext.job.invokeOnCompletion { client.close() }
        }

    @Provides
    @SingleIn(AppScope::class)
    @DataStoreScope
    fun provideDataStoreScope(
        @AppCoroutineScope appScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): CoroutineScope = CoroutineScope(SupervisorJob(appScope.coroutineContext.job) + ioDispatcher)

    @Provides
    @SingleIn(AppScope::class)
    fun providePreferencesStore(
        paths: AppStoragePaths,
        @AppCoroutineScope appScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        @DataStoreScope dataStoreScope: CoroutineScope,
    ): PreferencesStore = DataStorePreferencesStore.atPath(
        producePath = { paths.preferencesPath },
        cleanupScope = appScope,
        cleanupDispatcher = ioDispatcher,
        dataStoreScope = dataStoreScope,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideInlineImageDimensionsStore(
        paths: AppStoragePaths,
        @AppCoroutineScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): InlineImageDimensionsStore = InlineImageDimensionsStore(
        persister = FileInlineImageDimensionsPersister(File(paths.inlineImageDimensionsPath)),
        scope = scope,
        ioDispatcher = ioDispatcher,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideElevationService(sharedHttp: SharedHttpClient): ElevationService = createElevationService(sharedHttp)

    @Provides
    @SingleIn(AppScope::class)
    fun provideSavedTracePathStore(
        rustHostProvider: RustRuntimeHostProvider,
        clock: AppClock,
    ): RustSavedTracePathStore = RustSavedTracePathStore(
        hostProvider = rustHostProvider,
        now = clock::nowEpochSeconds,
    )

    @Binds
    fun bindSavedTracePathStore(store: RustSavedTracePathStore): SavedTracePathStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideDebugLogStore(rustHostProvider: RustRuntimeHostProvider): DebugLogStore =
        RustDebugLogStore(rustHostProvider)

    @Provides
    @SingleIn(AppScope::class)
    fun provideDebugLogBuffer(
        store: DebugLogStore,
        @AppCoroutineScope appScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): DebugLogBuffer = DebugLogBuffer(
        store = store,
        scope = CoroutineScope(SupervisorJob(appScope.coroutineContext.job) + ioDispatcher),
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideRxLogStore(
        rustHostProvider: RustRuntimeHostProvider,
        @AppCoroutineScope scope: CoroutineScope,
        activePartition: ActivePartitionTracker,
    ): RustRxLogStore = RustRxLogStore(
        hostProvider = rustHostProvider,
        scope = scope,
        activeRadioId = activePartition.currentRadioId,
    )

    @Binds
    fun bindRxLogStore(store: RustRxLogStore): RxLogStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideDiscoveredNodeStore(rustHostProvider: RustRuntimeHostProvider): RustDiscoveredNodeStore =
        RustDiscoveredNodeStore(rustHostProvider)

    @Binds
    fun bindDiscoveredNodeStore(store: RustDiscoveredNodeStore): DiscoveredNodeStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideMeshNodeDirectoryStore(rustHostProvider: RustRuntimeHostProvider): RustMeshNodeDirectoryStore =
        RustMeshNodeDirectoryStore(rustHostProvider)

    @Provides
    @SingleIn(AppScope::class)
    fun provideContactStore(rustHostProvider: RustRuntimeHostProvider): RustContactStore =
        RustContactStore(rustHostProvider)

    @Binds
    fun bindContactStore(store: RustContactStore): ContactStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideConversationListStore(rustHostProvider: RustRuntimeHostProvider): RustConversationListStore =
        RustConversationListStore(rustHostProvider)

    @Binds
    fun bindConversationListStore(store: RustConversationListStore): ConversationListStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideRoomMembershipStore(rustHostProvider: RustRuntimeHostProvider): RustRoomMembershipStore =
        RustRoomMembershipStore(rustHostProvider)

    @Binds
    fun bindRoomMembershipStore(store: RustRoomMembershipStore): RoomMembershipStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideRemoteAdminTargetStore(rustHostProvider: RustRuntimeHostProvider): RustRemoteAdminTargetStore =
        RustRemoteAdminTargetStore(rustHostProvider)

    @Binds
    fun bindRemoteAdminTargetStore(store: RustRemoteAdminTargetStore): RemoteAdminTargetStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideIdentityKeyGenerator(): IdentityKeyGenerator = RustIdentityKeyGenerator

    @Provides
    @SingleIn(AppScope::class)
    fun provideDeviceStore(rustHostProvider: RustRuntimeHostProvider): RustDeviceStore =
        RustDeviceStore(rustHostProvider)

    @Provides
    @SingleIn(AppScope::class)
    fun provideUnreadCountsStore(rustHostProvider: RustRuntimeHostProvider): RustUnreadCountsStore =
        RustUnreadCountsStore(rustHostProvider)

    @Provides
    @SingleIn(AppScope::class)
    fun provideTextRulesRepository(rustHostProvider: RustRuntimeHostProvider): RustTextRulesRepository =
        RustTextRulesRepository(rustHostProvider)

    @Provides
    @SingleIn(AppScope::class)
    fun provideBlockedChannelSenderStore(rustHostProvider: RustRuntimeHostProvider): RustBlockedChannelSenderStore =
        RustBlockedChannelSenderStore(rustHostProvider)

    @Provides
    @SingleIn(AppScope::class)
    fun provideNodeSnapshotStore(rustHostProvider: RustRuntimeHostProvider): RustNodeSnapshotStore =
        RustNodeSnapshotStore(rustHostProvider)

    @Binds
    fun bindNodeSnapshotStore(store: RustNodeSnapshotStore): NodeSnapshotStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideReactionStore(rustHostProvider: RustRuntimeHostProvider): RustReactionStore =
        RustReactionStore(rustHostProvider)

    @Binds
    fun bindReactionStore(store: RustReactionStore): ReactionStore

    @Provides
    @SingleIn(AppScope::class)
    fun provideMalwareDomainFilter(
        paths: AppStoragePaths,
        preferences: PreferencesStore,
        @AppCoroutineScope scope: CoroutineScope,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        sharedHttp: SharedHttpClient,
    ): MalwareDomainFilter = defaultMalwareDomainFilter(
        cacheDirectory = File(paths.malwareCacheDirPath),
        preferences = preferences,
        scope = scope,
        sharedHttp = sharedHttp,
        workContext = defaultDispatcher,
        ioDispatcher = ioDispatcher,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideLinkPreviewCache(
        paths: AppStoragePaths,
        rustHostProvider: RustRuntimeHostProvider,
        chatDisplayPreferences: ChatDisplayPreferencesStore,
        @AppCoroutineScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        sharedHttp: SharedHttpClient,
        clock: AppClock,
        previewImageProcessor: PreviewImageProcessor,
        malwareDomainFilter: MalwareDomainFilter,
    ): LinkPreviewCache = createLinkPreviewCache(
        settings = object : LinkPreviewSettings {
            override var previewsEnabled: Boolean
                get() = chatDisplayPreferences.state.value.linkPreviewsEnabled
                set(value) {
                    chatDisplayPreferences.setLinkPreviewsEnabled(value)
                }
            override var autoResolveDM: Boolean
                get() = chatDisplayPreferences.state.value.linkPreviewsAutoResolveDM
                set(value) {
                    chatDisplayPreferences.setLinkPreviewsAutoResolveDM(value)
                }
            override var autoResolveChannels: Boolean
                get() = chatDisplayPreferences.state.value.linkPreviewsAutoResolveChannels
                set(value) {
                    chatDisplayPreferences.setLinkPreviewsAutoResolveChannels(value)
                }
        },
        scope = scope,
        sharedHttp = sharedHttp,
        now = { clock.nowEpochSeconds() },
        fetchContext = ioDispatcher,
        imageProcessor = previewImageProcessor,
        store = RustLinkPreviewStore(rustHostProvider),
        isBlockedHost = malwareDomainFilter::isBlocked,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providePendingExternalUrl(): PendingExternalUrl = PendingExternalUrl()

    @Provides
    @SingleIn(AppScope::class)
    fun provideTranslationTargetPreferencesStore(
        preferences: PreferencesStore,
        @AppCoroutineScope scope: CoroutineScope,
    ): TranslationTargetPreferencesStore = TranslationTargetPreferencesStore(preferences, scope)

    @Provides
    @SingleIn(AppScope::class)
    fun provideWhatsNewStore(preferences: PreferencesStore, @AppCoroutineScope scope: CoroutineScope): WhatsNewStore =
        WhatsNewStore(preferences, scope)

    @Provides
    @SingleIn(AppScope::class)
    fun provideEntitlementStore(
        preferences: PreferencesStore,
        @AppCoroutineScope scope: CoroutineScope,
    ): EntitlementStore = EntitlementStore(preferences, scope)

    @Provides
    @SingleIn(AppScope::class)
    fun provideOnboardingStateStore(preferences: PreferencesStore): OnboardingStateStore =
        OnboardingStateStore(preferences)

    @Provides
    @SingleIn(AppScope::class)
    fun provideDraftStore(preferences: PreferencesStore, @AppCoroutineScope scope: CoroutineScope): DraftStore {
        val logger = PersistentLogger(scope, category = "SettingsService")
        return DraftStore.loading(preferences, scope, logger::warning)
    }

    @Provides
    @SingleIn(AppScope::class)
    @RecentEmojis
    fun provideRecentEmojisStore(preferences: PreferencesStore): RecentEmojisStore = RecentEmojisStore(preferences)

    @Provides
    @SingleIn(AppScope::class)
    @FrequentEmojis
    fun provideFrequentEmojisStore(preferences: PreferencesStore): RecentEmojisStore = RecentEmojisStore(
        preferences = preferences,
        maxRecent = RecentEmojisStore.MAX_FREQUENT,
        prefsKey = RecentEmojisStore.FREQUENT_PREFS_KEY,
        emptyFallback = emptyList(),
    )
}

interface AppLifecycleHooks {
    fun platformDiagnostics(): PlatformDiagnostics

    suspend fun onPlatformForeground()
    fun onPlatformForegroundChanged(isForeground: Boolean)
    fun onPlatformAppReady()
    fun onPlatformStartRuntime()
}

interface HostTransportCapabilities : one.meshcore.connection.MeshLinkFactory {
    val locationService: LocationService?
    val isOfflineFlow: StateFlow<Boolean>
    val bleScanController: BleScanController
    val notificationPoster: PlatformNotificationPoster?
    val companionDeviceRegistry: CompanionDeviceRegistry?
    val isBillingEnabled: Boolean
    val wakefulScheduler: WakefulScheduler
    val wakeLockGuard: WakeLockGuard?

    fun isDarkAppearancePreferred(): Boolean
    fun isNetworkOffline(): Boolean
    fun isNotificationsAuthorized(): Boolean

    fun logNotificationDiagnostic(message: String)
}

data class SimulatorSessionSpec(val handle: String, val deviceName: String, val device: DeviceDto, val link: MeshLink)

interface RadioActionsPort {
    suspend fun refreshUnread()

    suspend fun sendSelfAdvert(flood: Boolean, allowLocationPrompt: Boolean): SendAdvertShortcutOutcome

    suspend fun enqueueSendMessage(request: MeshCoreDeepLink.SendMessage): SendMessageShortcutOutcome =
        SendMessageShortcutOutcome.MustForeground

    suspend fun sendAdvertShortcut(flood: Boolean): SendAdvertShortcutOutcome =
        sendSelfAdvert(flood, allowLocationPrompt = false)

    suspend fun sendRadioCliCommand(publicKey: ByteArray, command: String, timeout: Duration): String

    fun buildToolsCliLocal(): ServiceToolsCliLocalBridge?
}

private fun createUncaughtScopeExceptionHandler(
    scopeLabel: String,
    errorLogScope: CoroutineScope,
): CoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
    val redactedTrace = LogRedaction.redactText(
        "Uncaught coroutine exception on $scopeLabel: ${throwable.stackTraceToString()}",
    )
    System.err.println(redactedTrace)
    if (DebugLogBuffer.isCollectionEnabled()) {
        val redactedMessage = LogRedaction.redactText(
            "Uncaught coroutine exception: ${throwable::class.simpleName}: ${throwable.message.orEmpty()}",
        )
        errorLogScope.launch {
            DebugLogBuffer.record(
                DebugLogEntryDto.of(
                    id = Uuid.random(),
                    timestamp = System.currentTimeMillis(),
                    level = DebugLogLevel.ERROR,
                    source = DebugLogSource(PersistentLogger.DEFAULT_SUBSYSTEM, scopeLabel),
                    message = redactedMessage,
                ),
            )
        }
    }
}
