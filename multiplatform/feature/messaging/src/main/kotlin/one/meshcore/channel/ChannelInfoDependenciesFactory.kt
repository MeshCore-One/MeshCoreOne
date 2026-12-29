package one.meshcore.channel

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import one.meshcore.backup.ChannelDto
import one.meshcore.chat.ConversationListStore
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.ListInvalidationBus
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ChannelRef
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.removeDeliveredForChannel
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.ui.regionDiscoverStatusMessage

@Inject
@SingleIn(AppScope::class)
class ChannelInfoDependenciesFactory(
    private val appContext: Context,
    private val conversationListStore: ConversationListStore,
    private val rustHostProvider: RustRuntimeHostProvider,
    private val activeSession: ActiveSessionProvider,
    private val runtimeChannels: AppRuntimeChannels,
    private val radioSettingsController: RadioSettingsCommandController,
    private val notificationCoordinator: NotificationCoordinator,
    private val listInvalidationBus: ListInvalidationBus,
) {
    private fun servicesForRadio(radioID: Uuid): RustHostServices? = activeSession.services?.takeIf {
        it.activeRadioId == radioID
    }

    internal suspend fun offlineChannelService(): ChannelService = ChannelService(
        host = rustHostProvider.awaitHost(),
        store = RustConversationListStore(rustHostProvider),
    )

    fun buildForRadio(radioID: Uuid): ChannelInfoController.Dependencies = ChannelInfoController.Dependencies(
        channelService = { servicesForRadio(radioID)?.channelService },
        radioId = { radioID },
        persistNotificationLevel = { ch, level ->
            conversationListStore.setChannelNotificationLevel(ch.id, level)
            notificationCoordinator.updateBadge()
            listInvalidationBus.notifyChanged()
        },
        persistPinned = { ch, fav ->
            saveChannelPin(conversationListStore, ch.id, fav) { listInvalidationBus.notifyChanged() }
        },
        persistFloodScope = { ch, scope ->
            conversationListStore.setChannelFloodScope(ch.id, scope)
            listInvalidationBus.notifyChanged()
        },
        deviceDefaultFloodScopeName = {
            runtimeChannels.connectedDefaultFloodScopeName.value.takeIf { servicesForRadio(radioID) != null }
        },
        knownRegions = {
            if (servicesForRadio(radioID) != null) runtimeChannels.connectedKnownRegions.value else emptyList()
        },
        discoverNearbyRegions = {
            if (servicesForRadio(radioID) != null) {
                radioSettingsController.runRegionDiscoveryForChannelInfo()
            } else {
                RegionDiscoverUiResult.SendFailed
            }
        },
        regionDiscoverMessage = { appContext.regionDiscoverStatusMessage(it) },
        addKnownRegion = { region ->
            if (servicesForRadio(radioID) != null) radioSettingsController.addKnownRegion(region)
        },
        removeKnownRegion = { region ->
            if (servicesForRadio(radioID) != null) radioSettingsController.removeKnownRegion(region)
        },
        clearChannelNotifications = { channelID, radio ->
            notificationCoordinator.removeDeliveredForChannel(radio, channelID)
            notificationCoordinator.updateBadge()
        },
        removeChannelShortcut = { channelID, radio ->
            notificationCoordinator.removeConversationShortcuts(listOf(ConversationKey.channel(radio, channelID)))
        },
        isRadioReady = {
            servicesForRadio(radioID) != null && activeSession.connectionState.value.isReady
        },
        savedChannel = { held -> conversationListStore.fetchChannelById(held.id) },
        offlineChannelService = { offlineChannelService() },
    )

    suspend fun loadChannelInfoContext(
        channelRef: ChannelRef,
        activeRadioId: Uuid,
    ): Pair<ChannelDto, ChannelInfoController.Dependencies>? {
        val channel = when (channelRef) {
            is ChannelRef.ById -> conversationListStore.fetchChannelById(channelRef.id)
                ?.takeIf { it.radioID == activeRadioId }
            is ChannelRef.BySecret -> conversationListStore.fetchChannels(activeRadioId)
                .firstOrNull { it.secret.toUppercaseHex().equals(channelRef.secretHex, ignoreCase = true) }
            is ChannelRef.BySlot -> conversationListStore.fetchChannels(activeRadioId)
                .firstOrNull { it.slotIndex == channelRef.slotIndex }
        } ?: return null
        return channel to buildForRadio(channel.radioID)
    }
}
