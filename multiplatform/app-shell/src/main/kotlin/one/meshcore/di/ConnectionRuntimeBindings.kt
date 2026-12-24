package one.meshcore.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import one.meshcore.chat.ChatPreviewPrewarmer
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.DeviceSyncListener
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.core.resources.R
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.NotificationCoordinatorEdges
import one.meshcore.notification.QuickReplyDraftStore
import one.meshcore.notification.StoredNotificationPreferences
import one.meshcore.notification.UnreadCounts
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.rust.ChatIngestCallbacks
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.bridge.RustEngineBridgeProvider
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.stores.RustNodeSnapshotStore
import one.meshcore.rust.stores.RustUnreadCountsStore
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.DebugLogStore
import one.meshcore.settings.DemoModeStore
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.RadioWifiStateStore
import one.meshcore.settings.ScreenshotChatFixtures
import one.meshcore.textrules.TextRulesStore

@ContributesTo(AppScope::class)
interface ConnectionRuntimeBindings {
    @Provides
    @SingleIn(AppScope::class)
    fun provideNotificationCoordinator(
        appContext: Context,
        ports: HostTransportCapabilities,
        activeConversation: ActiveConversationState,
        notificationPreferences: StoredNotificationPreferences,
        unreadCountsStore: RustUnreadCountsStore,
        activePartition: ActivePartitionTracker,
        listInvalidationBus: ListInvalidationBus,
        preferences: PreferencesStore,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        @AppCoroutineScope scope: CoroutineScope,
        clock: AppClock,
    ): NotificationCoordinator = NotificationCoordinator(
        poster = ports.notificationPoster,
        activeConversation = activeConversation,
        scope = scope,
        now = { clock.nowEpochSeconds() },
        edges = NotificationCoordinatorEdges(
            preferences = notificationPreferences,
            drafts = QuickReplyDraftStore(preferences = preferences, ioDispatcher = ioDispatcher),
            isAuthorized = { ports.isNotificationsAuthorized() },
            unreadCounts = {
                val radio = activePartition.currentRadioId()
                if (radio == null) UnreadCounts.Zero else unreadCountsStore.totals(radio)
            },
            onConversationsChanged = { listInvalidationBus.notifyChanged() },
            diagnostic = ports::logNotificationDiagnostic,
            logger = PersistentLogger(scope, category = "NotificationCoordinator"),
            mcoImageLabel = { appContext.getString(R.string.chats_mcoimg_image) },
            meshSeqLabel = { appContext.getString(R.string.chats_meshseq_sequence) },
        ),
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideActivePartitionTracker(
        rustHostProvider: RustRuntimeHostProvider,
        @AppCoroutineScope scope: CoroutineScope,
        preferences: PreferencesStore,
        activeSession: ActiveSessionProvider,
        demoModeStore: DemoModeStore,
    ): ActivePartitionTracker = ActivePartitionTracker(
        rustHostProvider = rustHostProvider,
        scope = scope,
        preferences = preferences,
        liveRadioId = { activeSession.radioId },
        fixtureRadioId = {
            val active = demoModeStore.isEnabled.value || demoModeStore.isScreenshotModeEnabled.value
            ScreenshotChatFixtures.RADIO_ID.takeIf { active }
        },
        activeRadioIdFlow = activeSession.activeRadioId,
    )

    @Provides
    @SingleIn(AppScope::class)
    @Suppress("LongMethod", "LongParameterList")
    fun provideAndroidRadioTransport(
        appContext: Context,
        @ConnectionCoroutineScope scope: CoroutineScope,
        clock: AppClock,
        ports: HostTransportCapabilities,
        activeSession: MutableActiveSessionProvider,
        deviceSyncListeners: Lazy<Set<DeviceSyncListener>>,
        preferences: PreferencesStore,
        intentStore: ConnectionIntentStore,
        notificationCoordinator: NotificationCoordinator,
        activeConversation: ActiveConversationState,
        nodePasswordStore: NodePasswordStore,
        channels: AppRuntimeChannels,
        slotOccupantHandler: ChannelSlotOccupantHandler,
        listInvalidationBus: ListInvalidationBus,
        connectionUi: ConnectionUiState,
        debugLogStore: DebugLogStore,
        activePartition: ActivePartitionTracker,
        prewarmer: ChatPreviewPrewarmer,
        envHelper: SharedChatEnvironmentHelper,
        textRulesStore: TextRulesStore,
        rustHostProvider: RustRuntimeHostProvider,
        rustBridgeProvider: RustEngineBridgeProvider,
        radioWifiStateStore: RadioWifiStateStore,
    ): AndroidRadioTransport = AndroidRadioTransport(
        scope = scope,
        links = ports,
        nowEpochSeconds = { clock.nowEpochSeconds() },
        rustHostProvider = rustHostProvider,
        rustBridgeProvider = rustBridgeProvider,
        activeSession = activeSession,
        preferences = preferences,
        intentStore = intentStore,
        connectionUi = connectionUi,
        activeConversation = activeConversation,
        radioWifiStateStore = radioWifiStateStore,
        wakefulScheduler = ports.wakefulScheduler,
        wakeLockGuard = ports.wakeLockGuard,
        listInvalidationBus = listInvalidationBus,
        onDeviceSynced = { deviceSyncListeners.value.forEach { it.onDeviceSynced() } },
        hostServicesFactory = { host, isInForeground, shouldNotifySyncCompleted ->
            RustHostServices(
                host = host,
                runtime = HostServicesRuntime(
                    scope = scope,
                    nowEpochSeconds = { clock.nowEpochSeconds() },
                    nodeSnapshotStore = RustNodeSnapshotStore(rustHostProvider),
                    isInForeground = isInForeground,
                ),
                deviceStore = RustDeviceStore(rustHostProvider),
                preferences = preferences,
                nodePasswordStore = nodePasswordStore,
                radioWifiStateStore = radioWifiStateStore,
                debugLogStore = debugLogStore,
                textRulesStore = textRulesStore,
                activeConversation = activeConversation,
                notificationCoordinator = notificationCoordinator,
                activePartition = activePartition,
                listInvalidationBus = listInvalidationBus,
                slotOccupantChanged = slotOccupantHandler,
                chatIngest = ChatIngestCallbacks(
                    warmConversationPreviews = { conversation -> prewarmer.prewarm(conversation) },
                    envInputs = { envHelper.primeEnvInputs(channels.localNodeName.value.orEmpty()) },
                    unknownSenderLabel = { appContext.getString(R.string.chats_message_sender_unknown) },
                    roomNameFallback = { appContext.getString(R.string.contacts_node_kind_room) },
                ),
                onDeviceSynced = { deviceSyncListeners.value.forEach { it.onDeviceSynced() } },
                shouldNotifySyncCompleted = shouldNotifySyncCompleted,
            )
        },
    )
}
