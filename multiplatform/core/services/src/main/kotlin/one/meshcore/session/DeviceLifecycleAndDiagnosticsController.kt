package one.meshcore.session

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.ConversationListStore
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.DeviceSelectionFilter
import one.meshcore.connection.DisconnectReason
import one.meshcore.connection.applyLastConnectionPersist
import one.meshcore.connection.clearLastConnection
import one.meshcore.connection.companionHandleMatches
import one.meshcore.connection.lastConnectedDeviceHandle
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.connection.lastConnectedReconnectRadioId
import one.meshcore.connection.readLastConnectedRadioId
import one.meshcore.contact.ContactStaleNodeRemover
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.PrefsStaleNodeCleanupPreferences
import one.meshcore.contact.StaleNodeCleanupScheduler
import one.meshcore.contact.StaleNodeRemovalResult
import one.meshcore.contact.staleNodeRemovalForConnection
import one.meshcore.contact.unfavoritedNodeCount
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppLoggers
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.CliTerminalReset
import one.meshcore.di.IoDispatcher
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.MainDispatcher
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.navigation.clearPendingLinks
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.clearQuickReplyRadioDrafts
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.sendRadioCLICommand
import one.meshcore.room.RoomMembershipStore
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.DeviceLocationPreferences
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.SettingsServiceError
import one.meshcore.settings.runDangerZoneFactoryReset
import one.meshcore.settings.setLatitudeVerified
import one.meshcore.settings.setLongitudeVerified
import one.meshcore.suspendRunCatchingException
import one.meshcore.tools.RxLogStore
import one.meshcore.tools.ServiceToolsCliLocalBridge
import uniffi.mc1_ffi.FfiSessionAction
import kotlin.time.Duration

private const val FACTORY_RESET_REBOOT_GRACE_MS = 1_000L

private suspend fun disassociateRemovedHandles(
    handles: Set<String>,
    companionDevices: CompanionDeviceRegistry?,
    dispatcher: CoroutineDispatcher,
) {
    if (handles.isEmpty() || companionDevices == null) return
    withContext(dispatcher) { handles.forEach(companionDevices::disassociate) }
}

private data class ResolvedRemoval(
    val lastRadioId: Uuid?,
    val effectiveRadioId: Uuid?,
    val shouldTearDown: Boolean,
    val handlesToDisassociate: Set<String>,
)

private suspend fun resolveRemoval(
    targetRadioId: Uuid?,
    deleteData: Boolean,
    radioTransport: AndroidRadioTransport,
    deviceStore: RustDeviceStore,
    preferences: PreferencesStore,
    logger: PersistentLogger,
): ResolvedRemoval? {
    val lastRadioId = if (targetRadioId != null) {
        readLastConnectedRadioId({ preferences.lastConnectedRadioId() }, logger::warning, targetRadioId)
    } else {
        preferences.lastConnectedRadioId()
    }
    val lastHandle = preferences.lastConnectedDeviceHandle()
    val effectiveRadioId = targetRadioId ?: radioTransport.radioId ?: lastRadioId
    val existingEndpoints = if (targetRadioId != null) {
        deviceStore.fetchDeviceByRadioId(targetRadioId)?.endpoints ?: return null
    } else {
        effectiveRadioId?.let { deviceStore.fetchDeviceByRadioId(it)?.endpoints }.orEmpty()
    }
    val bleHandle = DeviceSelectionFilter.bleHandle(existingEndpoints)
    val shouldTearDown = targetRadioId == null ||
        lastRadioId == targetRadioId ||
        (bleHandle != null && radioTransport.currentHandle?.let { companionHandleMatches(it, bleHandle) } == true)
    val handlesToDisassociate = if (!deleteData || effectiveRadioId == null) {
        buildSet {
            if (targetRadioId == null && lastHandle != null) add(lastHandle)
            if (bleHandle != null) add(bleHandle)
        }
    } else {
        emptySet()
    }
    return ResolvedRemoval(lastRadioId, effectiveRadioId, shouldTearDown, handlesToDisassociate)
}

@Suppress("LongParameterList")
internal suspend fun executeDeviceRemoval(
    targetRadioId: Uuid?,
    deleteData: Boolean,
    radioTransport: AndroidRadioTransport,
    deviceStore: RustDeviceStore,
    preferences: PreferencesStore,
    companionDevices: CompanionDeviceRegistry?,
    ioDispatcher: CoroutineDispatcher,
    activePartition: ActivePartitionTracker?,
    navigation: NavigationCoordinator,
    serviceBridge: ConnectionServiceBridge,
    shortcuts: PlatformShortcutsBridge,
    onDataChanged: () -> Unit,
    logger: PersistentLogger,
    onTearDownExtra: suspend () -> Unit = {},
    onPersistRemoval: (suspend (radioId: Uuid?) -> Unit)? = null,
    onAfterRemoval: suspend () -> Unit = {},
) {
    val resolved = resolveRemoval(
        targetRadioId = targetRadioId,
        deleteData = deleteData,
        radioTransport = radioTransport,
        deviceStore = deviceStore,
        preferences = preferences,
        logger = logger,
    ) ?: return

    val work: suspend () -> Unit = {
        disassociateRemovedHandles(resolved.handlesToDisassociate, companionDevices, ioDispatcher)
        if (resolved.shouldTearDown) {
            if (targetRadioId == null || resolved.lastRadioId == targetRadioId) {
                applyLastConnectionPersist(
                    { preferences.clearLastConnection() },
                    logger,
                    "Failed to clear last connection",
                )
            }
            activePartition?.dropOfflinePartition()
            suspendRunCatchingException { radioTransport.disconnect() }.onFailure {
                logger.warning("Forget disconnect failed: ${it.message ?: it}")
            }
            if (targetRadioId == null || preferences.lastConnectedReconnectRadioId() == null) {
                serviceBridge.stopConnectionService()
            }
            onTearDownExtra()
        }
        if (onPersistRemoval != null) {
            onPersistRemoval(resolved.effectiveRadioId)
        } else if (resolved.effectiveRadioId != null) {
            suspendRunCatchingException { deviceStore.demoteToGhost(resolved.effectiveRadioId) }.onFailure {
                logger.warning("Failed to demote device in store: ${it.message ?: it}")
            }
        }
        if (!resolved.shouldTearDown) {
            if (preferences.lastConnectedRadioId() == null) {
                activePartition?.dropOfflinePartition()
            } else {
                activePartition?.refresh()
            }
        }
        onDataChanged()
        if (resolved.shouldTearDown || activePartition?.currentRadioId() == null) {
            navigation.clearPendingLinks()
            shortcuts.refreshSendMessageShortcuts()
        }
        onAfterRemoval()
    }
    if (resolved.shouldTearDown) radioTransport.withPairingSuspended(work) else work()
}

@Inject
@SingleIn(AppScope::class)
@Suppress("LongParameterList")
class DeviceLifecycleAndDiagnosticsController(
    @param:AppCoroutineScope private val appScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
    private val rustHostProvider: RustRuntimeHostProvider,
    private val deviceStore: RustDeviceStore,
    private val contactStore: ContactStore,
    private val conversationListStore: ConversationListStore,
    private val roomMembershipStore: RoomMembershipStore,
    private val preferences: PreferencesStore,
    private val locationPreferences: DeviceLocationPreferences,
    private val recentHopsStore: RecentHopsStore,
    private val staleCleanupPreferences: PrefsStaleNodeCleanupPreferences,
    private val discoveredNodeStore: DiscoveredNodeStore,
    private val rxLogStore: RxLogStore,
    private val draftEditors: ChatDraftEditors,
    private val cliTerminalReset: CliTerminalReset = CliTerminalReset {},
    private val listInvalidationBus: ListInvalidationBus,
    private val channels: AppRuntimeChannels,
    private val activePartition: Lazy<ActivePartitionTracker>,
    private val radioTransport: Lazy<AndroidRadioTransport>,
    private val appState: Lazy<AppSessionCoordinator>,
    private val notificationCoordinator: Lazy<NotificationCoordinator>,
    private val staleNodeCleanupScheduler: Lazy<StaleNodeCleanupScheduler>,
    private val companionDevices: CompanionDeviceRegistry,
    private val navigationCoordinator: NavigationCoordinator,
    private val settingsCommands: RadioSettingsCommandController,
    private val diagnosticsLogs: DiagnosticsLogController,
    appLoggers: AppLoggers,
    private val serviceBridge: ConnectionServiceBridge = ConnectionServiceBridge.NoOp,
    private val shortcuts: PlatformShortcutsBridge = PlatformShortcutsBridge.NoOp,
) {
    private val connectionLogger = appLoggers.connectionLogger

    val canDropOsBond: Boolean
        get() = companionDevices.canDropOsBond

    suspend fun sendRadioCliCommand(publicKey: ByteArray, command: String, timeout: Duration): String {
        val cli = radioTransport.value.services?.nodeCliCoordinator ?: throw RemoteNodeError.NotConnected
        return cli.sendRadioCLICommand(publicKey, command, timeout)
    }

    suspend fun powerOffDevice() {
        val transport = radioTransport.value
        (transport.services?.settingsService ?: error("No radio connected")).powerOff()
        transport.disconnect(DisconnectReason.POWER_OFF)
    }

    suspend fun rebootDevice() {
        try {
            (radioTransport.value.services?.settingsService ?: error("No radio connected")).reboot()
        } catch (error: SettingsServiceError.SessionError) {
            throw error.sessionError
        }
    }

    fun buildToolsCliLocal(): ServiceToolsCliLocalBridge? {
        val transport = radioTransport.value
        val hostServices = transport.services ?: return null
        return ServiceToolsCliLocalBridge(
            hostServices.host,
            advertSend = { flood ->
                settingsCommands.sendSelfAdvert(flood, allowLocationPrompt = false) ==
                    SendAdvertShortcutOutcome.Sent
            },
            radioCliSupported = { transport.services?.settingsService?.supportsRadioCli == true },
            settingsService = { transport.services?.settingsService },
            powerOff = { powerOffDevice() },
            setDeviceLatitude = {
                settingsCommands.requireSettingsService().setLatitudeVerified(it, settingsCommands.settingsLogger)
            },
            setDeviceLongitude = {
                settingsCommands.requireSettingsService().setLongitudeVerified(it, settingsCommands.settingsLogger)
            },
            onNameAdopted = { channels.localNodeName.value = it },
        )
    }

    fun setStaleCleanupThresholdDays(days: Int) {
        appScope.launch {
            staleCleanupPreferences.setThresholdDays(days)
            staleNodeCleanupScheduler.value.performCleanup(force = true)
        }
    }

    suspend fun unfavoritedCount(): Int {
        val radio = activePartition.value.currentRadioId() ?: return 0
        return unfavoritedNodeCount(radio, contactStore)
    }

    suspend fun removeUnfavorited(): StaleNodeRemovalResult {
        val transport = radioTransport.value
        val owner = transport.services ?: return StaleNodeRemovalResult(removed = 0, total = 0, finished = false)
        val radioID = transport.radioId ?: return StaleNodeRemovalResult(removed = 0, total = 0, finished = false)
        val startGen = transport.sessionGeneration
        val stillCurrent = {
            transport.sessionGeneration == startGen && transport.radioId == radioID
        }
        val result = staleNodeRemovalForConnection(
            radioID = radioID,
            service = owner.contactService,
            stillCurrent = stillCurrent,
            remove = { rid, service ->
                ContactStaleNodeRemover(
                    radioID = rid,
                    contactStore = service.store,
                    contactService = service,
                    nowSeconds = { 0L },
                    stillCurrent = stillCurrent,
                ).removeAllNonFavorites()
            },
        )
        listInvalidationBus.notifyChanged()
        return result
    }

    suspend fun factoryReset(): Boolean {
        val services = radioTransport.value.services ?: return false
        return runDangerZoneFactoryReset(
            servicesAvailable = true,
            sendReset = { services.factoryReset() },
            afterExpectedReboot = {
                delay(FACTORY_RESET_REBOOT_GRACE_MS)
                removeDevice(targetRadioId = null, deleteData = true, skipBeginRadioErase = true)
            },
        )
    }

    suspend fun forgetDevice(deleteData: Boolean) {
        removeDevice(targetRadioId = null, deleteData = deleteData, skipBeginRadioErase = false)
    }

    suspend fun removeDevice(
        targetRadioId: Uuid? = null,
        deleteData: Boolean = false,
        skipBeginRadioErase: Boolean = false,
    ) {
        executeDeviceRemoval(
            targetRadioId = targetRadioId,
            deleteData = deleteData,
            radioTransport = radioTransport.value,
            deviceStore = deviceStore,
            preferences = preferences,
            companionDevices = companionDevices,
            ioDispatcher = ioDispatcher,
            activePartition = activePartition.value,
            navigation = navigationCoordinator,
            serviceBridge = serviceBridge,
            shortcuts = shortcuts,
            onDataChanged = listInvalidationBus::notifyChanged,
            logger = connectionLogger,
            onTearDownExtra = {
                if (targetRadioId == null) {
                    withContext(ioDispatcher) { serviceBridge.scrubSensitiveExportCaches() }
                    diagnosticsLogs.onDeviceForgotten(deleteData)
                    cliTerminalReset.reset()
                }
            },
            onPersistRemoval = { radioId ->
                persistForgetPartition(
                    deleteData = deleteData,
                    radioId = radioId,
                    skipBeginRadioErase = skipBeginRadioErase,
                )
            },
            onAfterRemoval = {
                if (targetRadioId == null) appState.value.refreshUnread()
            },
        )
    }

    private suspend fun persistForgetPartition(deleteData: Boolean, radioId: Uuid?, skipBeginRadioErase: Boolean) {
        when {
            deleteData && radioId != null -> {
                val fallbackShortcutIds =
                    contactStore.fetchContacts(radioId).map { ConversationKey.direct(it.id).value } +
                        conversationListStore.fetchChannels(radioId)
                            .map { ConversationKey.channel(radioId, it.id).value } +
                        roomMembershipStore.fetchMemberships(radioId)
                            .map { ConversationKey.room(it.id).value }
                suspendRunCatchingException {
                    if (!skipBeginRadioErase) {
                        radioTransport.value.activateRustLifecycle()
                        appState.value.ensureRadioCleanupObservers()
                        val host = rustHostProvider.awaitHost()
                        host.dispatch(
                            FfiSessionAction.BeginRadioErase(
                                radioId = radioId.toFfiRadioId(),
                                isFactoryReset = false,
                            ),
                        )
                    }
                    rxLogStore.clear(radioId)
                    discoveredNodeStore.clear(radioId)
                    withContext(mainDispatcher) { draftEditors.retireRadioDrafts(radioId) }
                    notificationCoordinator.value.clearQuickReplyRadioDrafts(radioId)
                    locationPreferences.clear(radioId.value)
                    recentHopsStore.clear(radioId)
                }.onFailure {
                    connectionLogger.warning("Failed to delete device data from store: ${it.message ?: it}")
                }
                shortcuts.removeRadioShortcuts(radioId, fallbackShortcutIds)
            }
            !deleteData && radioId != null -> suspendRunCatchingException { deviceStore.demoteToGhost(radioId) }
                .onFailure { connectionLogger.warning("Failed to demote device in store: ${it.message ?: it}") }
        }
    }
}
