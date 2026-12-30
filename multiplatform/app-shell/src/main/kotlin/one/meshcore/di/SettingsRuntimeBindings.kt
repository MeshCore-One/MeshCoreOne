package one.meshcore.di

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Binds
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.staleCleanupBatchLimit
import one.meshcore.contact.ContactStaleNodeRemover
import one.meshcore.contact.PrefsStaleNodeCleanupPreferences
import one.meshcore.contact.StaleNodeCleanupScheduler
import one.meshcore.contact.StaleNodeRemovalResult
import one.meshcore.contact.StaleNodeRemoving
import one.meshcore.contact.getContacts
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SettingsDestination
import one.meshcore.remotenode.ui.RemoteAdminWorkspaces
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ui.NodeConfigImportWorkspace
import one.meshcore.tools.SessionToolWorkspace

private const val MILLIS_PER_SECOND = 1000L

@ContributesTo(AppScope::class)
interface SettingsRuntimeBindings {
    @Provides
    @SingleIn(AppScope::class)
    fun provideNodeConfigImportWorkspace(
        @AppCoroutineScope scope: CoroutineScope,
        navigation: NavigationCoordinator,
    ): NodeConfigImportWorkspace = NodeConfigImportWorkspace(
        scope = scope,
        isDestinationCurrent = {
            navigation.selectedTab.value == AppTab.SETTINGS &&
                navigation.selectedSetting.value == SettingsDestination.Device.ConfigImport
        },
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideRemoteAdminWorkspaces(
        @AppCoroutineScope scope: CoroutineScope,
        activeSession: ActiveSessionProvider,
        activeDeviceSettings: ActiveDeviceSettings,
    ): RemoteAdminWorkspaces = RemoteAdminWorkspaces(
        scope = scope,
        dependencies = RemoteAdminWorkspaces.Dependencies(
            repeaterAdminService = {
                val radioId = activeSession.radioId
                activeSession.services?.takeIf { radioId != null && it.activeRadioId == radioId }?.repeaterAdminService
            },
            roomAdminService = {
                val radioId = activeSession.radioId
                activeSession.services?.takeIf { radioId != null && it.activeRadioId == radioId }?.roomAdminService
            },
            contactService = {
                val radioId = activeSession.radioId
                activeSession.services?.takeIf { radioId != null && it.activeRadioId == radioId }?.contactService
            },
            nodeSnapshotService = {
                val radioId = activeSession.radioId
                activeSession.services?.takeIf { radioId != null && it.activeRadioId == radioId }?.nodeSnapshotService
            },
            radioId = { activeSession.radioId },
            isRadioConnected = {
                val radioId = activeSession.radioId
                radioId != null && activeSession.services?.activeRadioId == radioId
            },
            deviceHashSize = { activeDeviceSettings.routingHopBytes() },
        ),
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideStaleNodeCleanupScheduler(
        staleCleanupPreferences: PrefsStaleNodeCleanupPreferences,
        activeSession: ActiveSessionProvider,
        radioTransport: AndroidRadioTransport,
        listInvalidationBus: ListInvalidationBus,
        radioActions: RadioActionsPort,
        clock: AppClock,
    ): StaleNodeCleanupScheduler = StaleNodeCleanupScheduler(
        preferences = staleCleanupPreferences,
        remover = StaleNodeRemoving { olderThanDays ->
            val services = activeSession.services
            val radioId = activeSession.radioId
            if (services == null || radioId == null || services.activeRadioId != radioId) {
                StaleNodeRemovalResult(removed = 0, total = 0, finished = false)
            } else {
                val before = services.contactService.getContacts(radioId)
                val remover = ContactStaleNodeRemover(
                    radioID = radioId,
                    contactStore = services.contactStore,
                    contactService = services.contactService,
                    nowSeconds = { clock.nowEpochMillis() / MILLIS_PER_SECOND },
                    stillCurrent = {
                        activeSession.services === services && activeSession.radioId == radioId
                    },
                    maxBatchSize = { services.devicePlatform.staleCleanupBatchLimit },
                    shouldContinue = listInvalidationBus::isInForeground,
                )
                remover.removeStaleNodes(olderThanDays).also {
                    val afterIds = services.contactService.getContacts(radioId).map { c -> c.id }.toSet()
                    val deleted = before.filter { c -> c.id !in afterIds }
                    if (deleted.isNotEmpty()) radioActions.refreshUnread()
                    listInvalidationBus.notifyChanged()
                }
            }
        },
        nowSeconds = { clock.nowEpochMillis() / MILLIS_PER_SECOND },
        isAppForeground = listInvalidationBus::isInForeground,
        radioId = { activeSession.radioId },
        shouldSuppressBackoff = { !radioTransport.wantsConnection },
    )

    @Binds
    @IntoSet
    fun bindRemoteAdminSessionWorkspace(workspaces: RemoteAdminWorkspaces): SessionToolWorkspace
}
