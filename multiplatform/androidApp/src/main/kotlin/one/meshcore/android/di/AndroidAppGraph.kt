package one.meshcore.android.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.DependencyGraph
import dev.zacsweers.metro.Provides
import dev.zacsweers.metrox.viewmodel.ViewModelGraph
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import one.meshcore.android.AndroidCompanionDeviceRegistry
import one.meshcore.android.AndroidDocumentResultCoordinator
import one.meshcore.android.AndroidNotificationPoster
import one.meshcore.android.AskedPermissionsCache
import one.meshcore.android.MeshCoreWorkerFactory
import one.meshcore.android.rust.AndroidRustRuntimeController
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.DraftStore
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.chat.ui.ChatThreadRadioCollaborators
import one.meshcore.chat.ui.ChatThreadStoreCollaborators
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppLoggers
import one.meshcore.di.CoreAppGraph
import one.meshcore.di.DataStoreScope
import one.meshcore.di.DefaultDispatcher
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.IoDispatcher
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.MainDispatcher
import one.meshcore.di.RadioActionsPort
import one.meshcore.map.LocationService
import one.meshcore.map.MapSnapshotStore
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.network.SharedHttpClient
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.session.BillingStartupCoordinator
import one.meshcore.session.DefaultBackupCoordinator
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.textrules.TextRulesStore
import one.meshcore.whatsnew.WhatsNewStore

@DependencyGraph(AppScope::class)
interface AndroidAppGraph :
    CoreAppGraph,
    ViewModelGraph {
    val appContext: Context

    @AppCoroutineScope
    override val appScope: CoroutineScope

    @DataStoreScope
    val dataStoreScope: CoroutineScope

    @IoDispatcher
    val ioDispatcher: CoroutineDispatcher

    @MainDispatcher
    val mainDispatcher: CoroutineDispatcher

    @DefaultDispatcher
    val defaultDispatcher: CoroutineDispatcher

    val preferencesStore: PreferencesStore
    val sharedHttpClient: Lazy<SharedHttpClient>
    val activityBridge: ActivityBridge
    val askedPermissionsCache: AskedPermissionsCache
    val avatarPickerRelay: AvatarPickerRelay
    val documentRelays: AndroidDocumentRelays
    val documentResultCoordinator: AndroidDocumentResultCoordinator
    val appLoggers: AppLoggers
    val radioSettingsController: RadioSettingsCommandController
    val notificationActionsController: AndroidNotificationActionsController
    val billingStartupCoordinator: BillingStartupCoordinator
    val backupCoordinator: DefaultBackupCoordinator
    override val navigationCoordinator: NavigationCoordinator
    override val onboardingStateStore: OnboardingStateStore
    val chatDraftEditors: ChatDraftEditors
    val chatThreadStoreCollaborators: ChatThreadStoreCollaborators
    val chatThreadRadioCollaborators: ChatThreadRadioCollaborators
    val connectionIntentStore: ConnectionIntentStore
    val draftStore: DraftStore
    val listInvalidationBus: ListInvalidationBus
    val notificationCoordinator: NotificationCoordinator
    val radioActionsPort: RadioActionsPort
    val activeSessionProvider: MutableActiveSessionProvider
    val activePartitionTracker: ActivePartitionTracker
    val textRulesStore: TextRulesStore
    val whatsNewStore: WhatsNewStore
    val discoveredNodeStore: DiscoveredNodeStore
    val contactStore: ContactStore
    val conversationListStore: ConversationListStore
    val deviceStore: RustDeviceStore
    val locationService: LocationService
    val companionDeviceRegistry: CompanionDeviceRegistry
    val androidCompanionDeviceRegistry: AndroidCompanionDeviceRegistry
    val notificationPoster: AndroidNotificationPoster
    val hostTransportCapabilities: HostTransportCapabilities
    val rustRuntimeController: AndroidRustRuntimeController
    val workerFactory: MeshCoreWorkerFactory

    override val mapSnapshotStore: Lazy<MapSnapshotStore>
    val linkPreviewCache: Lazy<LinkPreviewCache>

    @DependencyGraph.Factory
    fun interface Factory {
        fun create(@Provides appContext: Context): AndroidAppGraph
    }
}
