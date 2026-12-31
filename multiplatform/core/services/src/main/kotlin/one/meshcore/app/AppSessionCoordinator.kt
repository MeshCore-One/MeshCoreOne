package one.meshcore.app

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.backup.DeviceDto
import one.meshcore.battery.BatteryDisplay
import one.meshcore.battery.BatteryRefreshCadence
import one.meshcore.battery.OCVPreset
import one.meshcore.channel.ChannelFloodScopeDeviceInputs
import one.meshcore.connection.ActiveLinkSwitch
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BleMac
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.ConnectionAlert
import one.meshcore.connection.ConnectionIntent
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionLinkDialFacts
import one.meshcore.connection.ConnectionLinkWifiDial
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.DeviceSelectionFilter
import one.meshcore.connection.HANDSHAKE_COMMAND_TIMEOUT
import one.meshcore.connection.PairingFailure
import one.meshcore.connection.PairingTarget
import one.meshcore.connection.RadioCleanupItem
import one.meshcore.connection.RadioCleanupState
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.SavedRadioDevice
import one.meshcore.connection.StatusPillInputs
import one.meshcore.connection.StatusPillState
import one.meshcore.connection.TransportType
import one.meshcore.connection.canArmBleReconnect
import one.meshcore.connection.captureConnectionWifiDial
import one.meshcore.connection.classifySavedDeviceConnectError
import one.meshcore.connection.companionPresenceHandlesToObserve
import one.meshcore.connection.isBluetoothUnauthorized
import one.meshcore.connection.lastConnectedDeviceHandle
import one.meshcore.connection.lastConnectedDeviceName
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.connection.lastConnectedReconnectRadioId
import one.meshcore.connection.savedDeviceMatchingCompanionHandle
import one.meshcore.connection.shouldRunForegroundWifiOrBleArm
import one.meshcore.connection.shouldStartConnectionOnRadioPresence
import one.meshcore.connection.statusPillState
import one.meshcore.connection.wifiForegroundReconnectFailedLine
import one.meshcore.contact.ContactStore
import one.meshcore.contact.WatchlistRefreshCoordinator
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppLoggers
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.CliTerminalReset
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.IoDispatcher
import one.meshcore.di.ListInvalidationBus
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.navigation.clearDeviceSettingsIfImportEnded
import one.meshcore.navigation.clearPendingLinks
import one.meshcore.navigation.clearPerRadioSelection
import one.meshcore.navigation.restoreNavigationState
import one.meshcore.navigation.setActiveRadioId
import one.meshcore.notification.BatteryNotifier
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.onboarding.OnboardingResumeInputs
import one.meshcore.onboarding.OnboardingStep
import one.meshcore.onboarding.suggestedStartingPath
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.stopAllKeepAlives
import one.meshcore.room.RoomMembershipStore
import one.meshcore.runExceptionFallback
import one.meshcore.runLoggedException
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.stores.RustUnreadCountsStore
import one.meshcore.session.ConnectionServiceBridge
import one.meshcore.session.DeviceLifecycleAndDiagnosticsController
import one.meshcore.session.PlatformShortcutsBridge
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.session.executeDeviceRemoval
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.RadioWifiLinkFacts
import one.meshcore.settings.RadioWifiStateStore
import one.meshcore.settings.RegionSelectionStore
import one.meshcore.settings.canRunSettingsStartupReads
import one.meshcore.suspendRunCatching
import one.meshcore.suspendRunCatchingException
import one.meshcore.tools.SessionToolWorkspace
import one.meshcore.transport.BondLostException
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.NotificationsNotEnabledException
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.activeOcvArray
import uniffi.mc1_store.PendingRadioEraseDto
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val RADIO_SESSION_ROOM_FAILED = "Radio session Room read failed"
private const val UNREAD_REFRESH_FAILED = "Unread count refresh failed"

@SingleIn(AppScope::class)
@Suppress("LongParameterList", "TooManyFunctions")
class AppSessionCoordinator(
    val radioTransport: AndroidRadioTransport,
    internal val intentStore: ConnectionIntentStore,
    internal val prefs: PreferencesStore,
    val scope: CoroutineScope,
    val connectionUi: ConnectionUiState,
    internal val navigation: NavigationCoordinator,
    internal val sessionToolWorkspaces: Set<SessionToolWorkspace> = emptySet(),
    internal val radioWifiLinkFactsProvider: () -> RadioWifiLinkFacts? = { null },
    internal val batteryNotifier: BatteryNotifier? = null,
    logger: PersistentLogger? = null,
    private val bluetoothAdapterEnabled: () -> Boolean = { true },
    private val onContactsChanged: () -> Unit = {},
    internal val deviceStore: RustDeviceStore? = null,
    internal val contactStore: ContactStore? = null,
    internal val roomMembershipStore: RoomMembershipStore? = null,
    private val companionDevices: CompanionDeviceRegistry? = null,
    private val activePartition: Lazy<ActivePartitionTracker>? = null,
    internal val serviceBridge: ConnectionServiceBridge = ConnectionServiceBridge.NoOp,
    private val shortcuts: PlatformShortcutsBridge = PlatformShortcutsBridge.NoOp,
    private val radioSettings: Lazy<RadioSettingsCommandController>? = null,
    private val deviceLifecycle: Lazy<DeviceLifecycleAndDiagnosticsController>? = null,
    private val unreadCountsStore: RustUnreadCountsStore? = null,
    private val channels: AppRuntimeChannels? = null,
    private val activeDeviceSettings: ActiveDeviceSettings? = null,
    private val notificationCoordinator: Lazy<NotificationCoordinator>? = null,
    private val cliTerminalReset: CliTerminalReset = CliTerminalReset {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ConnectionActions {
    @Inject
    constructor(
        radioTransport: AndroidRadioTransport,
        intentStore: ConnectionIntentStore,
        prefs: PreferencesStore,
        deviceStore: RustDeviceStore,
        contactStore: ContactStore,
        roomMembershipStore: RoomMembershipStore,
        unreadCountsStore: RustUnreadCountsStore,
        @AppCoroutineScope scope: CoroutineScope,
        connectionUi: ConnectionUiState,
        navigation: NavigationCoordinator,
        sessionToolWorkspaces: Set<SessionToolWorkspace>,
        radioWifiStateStore: RadioWifiStateStore,
        notificationCoordinator: Lazy<NotificationCoordinator>,
        listInvalidationBus: ListInvalidationBus,
        appLoggers: AppLoggers,
        ports: HostTransportCapabilities,
        companionDevices: CompanionDeviceRegistry,
        activePartition: Lazy<ActivePartitionTracker>,
        serviceBridge: ConnectionServiceBridge,
        shortcuts: PlatformShortcutsBridge,
        radioSettings: Lazy<RadioSettingsCommandController>,
        deviceLifecycle: Lazy<DeviceLifecycleAndDiagnosticsController>,
        channels: AppRuntimeChannels,
        activeDeviceSettings: ActiveDeviceSettings,
        cliTerminalReset: CliTerminalReset,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        radioTransport = radioTransport,
        intentStore = intentStore,
        prefs = prefs,
        scope = scope,
        connectionUi = connectionUi,
        navigation = navigation,
        sessionToolWorkspaces = sessionToolWorkspaces,
        radioWifiLinkFactsProvider = {
            radioWifiStateStore.linkFacts(
                radioTransport.radioId,
                radioTransport.state.value.isReady,
            )
        },
        batteryNotifier = notificationCoordinator.value,
        logger = appLoggers.connectionLogger,
        bluetoothAdapterEnabled = ports::bluetoothAdapterEnabled,
        onContactsChanged = { listInvalidationBus.notifyChanged() },
        deviceStore = deviceStore,
        contactStore = contactStore,
        roomMembershipStore = roomMembershipStore,
        companionDevices = companionDevices,
        activePartition = activePartition,
        serviceBridge = serviceBridge,
        shortcuts = shortcuts,
        radioSettings = radioSettings,
        deviceLifecycle = deviceLifecycle,
        unreadCountsStore = unreadCountsStore,
        channels = channels,
        activeDeviceSettings = activeDeviceSettings,
        notificationCoordinator = notificationCoordinator,
        cliTerminalReset = cliTerminalReset,
        ioDispatcher = ioDispatcher,
    )

    internal val logger = logger ?: PersistentLogger(scope, category = "AndroidRadioTransport")
    private val effectiveDeviceStore: RustDeviceStore get() = deviceStore ?: radioTransport.rustDeviceStore

    internal val mutableActiveLinkSwitch = MutableStateFlow<ActiveLinkSwitch?>(null)
    val activeLinkSwitch: StateFlow<ActiveLinkSwitch?> = mutableActiveLinkSwitch.asStateFlow()
    internal val linkSwitchMutex = Mutex()
    internal var linkSwitchJob: Job? = null

    private val mutableRadioCleanup = MutableStateFlow<List<RadioCleanupItem>>(emptyList())
    val radioCleanup: StateFlow<List<RadioCleanupItem>> = mutableRadioCleanup.asStateFlow()
    private val pendingEraseRadioIds = MutableStateFlow<Set<Uuid>>(emptySet())
    private var rustPairingSettledJob: Job? = null
    private var rustEraseEventsJob: Job? = null
    private var rustPendingErasesResumed: Boolean = false

    private val initialOfflineRefreshMutex = Mutex()

    @Volatile
    private var initialOfflineDataLoaded = false
    private var activeInitialOfflineRefresh: Deferred<Unit>? = null

    val isInitialOfflineDataLoaded: Boolean get() = initialOfflineDataLoaded

    val connectionState: StateFlow<RadioConnectionState> get() = radioTransport.state
    val watchlistRefresh = WatchlistRefreshCoordinator(
        rustHostProvider = radioTransport.rustHostProvider,
        fetchBatteries = { radioTransport.nodeSnapshotStore.fetchLatestBatterySnapshots(it) },
        fetchTelemetryBatteries = { radioTransport.nodeSnapshotStore.fetchLatestTelemetryBatterySnapshots(it) },
        nowEpochSeconds = radioTransport.nowEpochSeconds,
        radioId = { radioTransport.radioId },
        connectionState = { connectionState.value },
        onContactsChanged = onContactsChanged,
        defaultScope = scope,
    )
    val settingsStartupReadsAllowed =
        connectionState.map(::canRunSettingsStartupReads)
            .stateIn(scope, SharingStarted.Eagerly, false)
    val statusPill = combine(
        connectionUi.syncFailedPillVisible,
        connectionUi.syncActivityCount,
        connectionState,
        connectionUi.showReadyToast,
        connectionUi.disconnectedPillVisible,
    ) { failed, count, state, ready, disc ->
        statusPillState(StatusPillInputs(failed, count, state, ready, disc))
    }.stateIn(scope, SharingStarted.Eagerly, StatusPillState.Hidden)

    internal val batteryReading = MutableStateFlow<BatteryInfo?>(null)
    val battery: StateFlow<BatteryInfo?> = batteryReading.asStateFlow()
    internal val batteryOcvReading = MutableStateFlow(OCVPreset.LI_ION.ocvArray)
    val batteryOcvArray: StateFlow<List<Int>> = batteryOcvReading.asStateFlow()
    val connectionAlert: StateFlow<ConnectionAlert?> = connectionUi.connectionAlert
    val shouldShowConnectPicker: StateFlow<Boolean> = connectionUi.shouldShowConnectPicker
    val transportType: StateFlow<TransportType?> get() = radioTransport.transportType
    val currentTransportType: TransportType? get() = radioTransport.currentTransportType

    fun consumeConnectPicker() = connectionUi.consumeConnectPicker()
    fun consumeCompanionPairingOnPicker() = connectionUi.consumeCompanionPairingOnPicker()

    private var boundHostServices: RustHostServices? = null
    private var lastLinked: Boolean = false
    private var servicesSeen = false
    private var navigatedRadioId: Uuid? = null
    private var surfacedBondLossMac: BleMac? = null
    private var contactEventsCollector: Job? = null
    internal var batteryEventsCollector: Job? = null
    private var batteryPoller: Job? = null
    private var companionRemovalJob: Job? = null
    private val removeRetryMutex = Mutex()
    private val batteryPublishMutex = Mutex()

    @Volatile
    internal var isForeground = true
    private var lastBatterySuccessMark: TimeMark? = null
    private var lastBatteryAttemptMark: TimeMark? = null

    init {
        scope.launch {
            radioTransport.state.collect { state ->
                watchlistRefresh.onConnectionState(state)
                suspendRunCatchingException { onConnectionTransition(state, radioTransport.services) }.onFailure {
                    this@AppSessionCoordinator.logger.warning("Connection state step failed: ${it.message ?: it}")
                }
            }
        }
    }

    private suspend fun onConnectionTransition(state: RadioConnectionState, services: RustHostServices?) {
        reconcileLinkSwitchOnStateChange()
        if (!state.isConnected) {
            cliTerminalReset.reset()
        } else {
            prefs.lastConnectedDeviceName()?.let { channels?.localNodeName?.value = it }
        }
        val isLinked = services != null
        val needsCollectorBind = services != null && boundHostServices !== services
        val membershipChanged = !servicesSeen || lastLinked != isLinked || needsCollectorBind
        servicesSeen = true
        lastLinked = isLinked
        updateNavigationForTransition(state, services)
        if (needsCollectorBind) {
            boundHostServices = services
            contactEventsCollector?.cancel()
            contactEventsCollector = scope.launch {
                services.contactService.isNodeStorageFull.collect { connectionUi.isNodeStorageFull = it }
            }
            startBatteryCollector(services.batteryEvents)
        }
        if (services != null && state.isConnected) {
            if (batteryPoller?.isActive != true) startBatteryPollerIfForeground()
        } else {
            stopBatteryPoller()
            if (state is RadioConnectionState.Disconnected || state is RadioConnectionState.BondLost) {
                clearCachedBatteryState()
            }
        }
        if (state.isReady && services != null) {
            notificationCoordinator?.let { coordinator ->
                runLoggedException(logger::warning, RADIO_SESSION_ROOM_FAILED, fallback = {}) {
                    coordinator.value.updateBadge()
                }
            }
        }
        routeBondLoss(state)
        updateConnectionUi(state, isLinked, membershipChanged)
    }

    suspend fun awaitInitialOfflineData() {
        val pending = initialOfflineRefreshMutex.withLock {
            ensureInitialOfflineRefreshLocked()
        } ?: return
        pending.await()
    }

    fun startInitialOfflineData() {
        scope.launch {
            initialOfflineRefreshMutex.withLock {
                ensureInitialOfflineRefreshLocked()
            }
        }
    }

    private fun ensureInitialOfflineRefreshLocked(): Deferred<Unit>? {
        if (initialOfflineDataLoaded) return null
        activeInitialOfflineRefresh?.takeIf { it.isActive }?.let { return it }
        var created: Deferred<Unit>? = null
        created = scope.async(start = CoroutineStart.LAZY) {
            var completed = false
            try {
                activePartition?.value?.refresh()
                refreshUnread()
                navigation.restoreNavigationState(
                    activeRadioId = activePartition?.value?.currentRadioId(),
                    isConnected = radioTransport.state.value.isConnected,
                )
                completed = true
            } finally {
                withContext(NonCancellable) {
                    initialOfflineRefreshMutex.withLock {
                        if (completed) initialOfflineDataLoaded = true
                        if (activeInitialOfflineRefresh === created) activeInitialOfflineRefresh = null
                    }
                }
            }
        }
        activeInitialOfflineRefresh = created
        created.start()
        return created
    }

    fun startRadioSessionObservers() {
        startInitialOfflineData()
        observeConnectedDeviceChannels()
        observeStoredRadioSelection()
        scope.launch { suspendRunCatching { ensureRadioCleanupObservers() } }
    }

    private fun observeConnectedDeviceChannels() {
        val settings = activeDeviceSettings ?: return
        val runtimeChannels = channels ?: return
        scope.launch {
            settings.connectedDevice.collect { device ->
                if (device == null) {
                    runtimeChannels.connectedKnownRegions.value = emptyList()
                    runtimeChannels.connectedDefaultFloodScopeName.value = null
                    runtimeChannels.connectedSupportsUnscopedFloodSend = false
                    runtimeChannels.clientRepeat.value = false
                } else {
                    val inputs = ChannelFloodScopeDeviceInputs.fromDevice(
                        knownRegions = device.knownRegions,
                        defaultFloodScopeName = device.defaultFloodScopeName,
                        firmwareVersion = device.firmwareVersion,
                    )
                    runtimeChannels.connectedKnownRegions.value = inputs.knownRegions
                    runtimeChannels.connectedDefaultFloodScopeName.value = inputs.defaultFloodScopeName
                    runtimeChannels.connectedSupportsUnscopedFloodSend = inputs.supportsUnscopedFloodSend
                    runtimeChannels.clientRepeat.value = device.clientRepeat
                    if (device.nodeName.isNotBlank()) {
                        runtimeChannels.localNodeName.value = device.nodeName
                    }
                }
            }
        }
    }

    private fun observeStoredRadioSelection() {
        scope.launch {
            prefs.observeString(PersistenceKeys.LAST_CONNECTED_RADIO_ID).collectLatest { raw ->
                navigation.setActiveRadioId(raw?.let(Uuid::parseOrNull))
            }
        }
    }

    suspend fun refreshUnread() {
        val runtimeChannels = channels ?: return
        runLoggedException(logger::warning, UNREAD_REFRESH_FAILED, fallback = {}) {
            val radio = activePartition?.value?.currentRadioId() ?: prefs.lastConnectedRadioId()
            val device = radio?.let { effectiveDeviceStore.fetchDeviceByRadioId(it) }
            runtimeChannels.selfPublicKeyBytes.value = device?.publicKey
            runtimeChannels.maxContactsCap.value = device?.maxContacts
            runtimeChannels.maxChannelsCap.value = device?.maxChannels
            runtimeChannels.unreadCount.value = if (radio == null || unreadCountsStore == null) {
                0
            } else {
                val counts = unreadCountsStore.totals(radio)
                counts.contacts + counts.channels + counts.rooms
            }
        }
    }

    private fun updateNavigationForTransition(state: RadioConnectionState, services: RustHostServices?) {
        val isOwner = { radioTransport.state.value == state && radioTransport.services === services }
        if (!isOwner()) return
        if (services != null) {
            if (navigatedRadioId != null && radioTransport.radioId != navigatedRadioId) {
                sessionToolWorkspaces.forEach { it.reset(isOwner) }
                navigation.clearPerRadioSelection()
            }
            navigatedRadioId = radioTransport.radioId
            if (state.isReady) sessionToolWorkspaces.forEach { it.reattach(isOwner) }
        } else if (state is RadioConnectionState.Disconnected || state is RadioConnectionState.BondLost) {
            sessionToolWorkspaces.forEach { it.reset(isOwner) }
            navigation.clearPendingLinks()
            navigation.clearDeviceSettingsIfImportEnded(identityRebuildUnpublished = false)
        }
    }

    private fun routeBondLoss(state: RadioConnectionState) {
        if (state !is RadioConnectionState.BondLost) {
            surfacedBondLossMac = null
            return
        }
        if (surfacedBondLossMac == state.mac) return
        surfacedBondLossMac = state.mac
        val target = PairingTarget.Ble(state.mac)
        val routed = connectionUi.connectionAlert.value
            .let { it is ConnectionAlert.Pairing && it.target == target }
        if (!routed) connectionUi.presentPairingFailure(PairingFailure.ConnectionFailed(target, true))
    }

    private suspend fun updateConnectionUi(
        state: RadioConnectionState,
        hasServices: Boolean,
        membershipChanged: Boolean,
    ) {
        if (hasServices) {
            connectionUi.hideDisconnectedPill()
            connectionUi.clearPairingFailure()
            return
        }
        val lastId = prefs.lastConnectedReconnectRadioId()?.value
        val suppress = intentStore.restore().isUserDisconnected
        if (membershipChanged) {
            connectionUi.handleDisconnect(state, lastId, suppress)
        } else {
            connectionUi.updateDisconnectedPillState(state, lastId, suppress)
        }
    }

    internal fun startBatteryCollector(events: Flow<BatteryInfo>): Job {
        batteryEventsCollector?.cancel()
        return scope.launch {
            events.collect { reading ->
                suspendRunCatchingException {
                    lastBatterySuccessMark = TimeSource.Monotonic.markNow()
                    publishBattery(reading)
                }
            }
        }.also { batteryEventsCollector = it }
    }

    suspend fun refreshBattery() {
        radioTransport.services?.let { readDeviceBattery { it.getBattery() }?.let { b -> publishBattery(b) } }
    }

    suspend fun fetchBatteryIfOverdue() {
        val live = radioTransport.services ?: return
        if (!BatteryRefreshCadence.isFetchOverdue(lastBatterySuccessMark?.elapsedNow())) return
        if (lastBatteryAttemptMark?.elapsedNow()?.let { it < BATTERY_FAILURE_BACKOFF } == true) return
        lastBatteryAttemptMark = TimeSource.Monotonic.markNow()
        readDeviceBattery { live.getBattery() }?.let {
            lastBatterySuccessMark = TimeSource.Monotonic.markNow()
            publishBattery(it)
        }
    }

    internal fun stopBatteryPoller() {
        batteryPoller?.cancel()
        batteryPoller = null
    }

    internal fun startBatteryPollerIfForeground() {
        stopBatteryPoller()
        if (!isForeground || radioTransport.services == null) return
        batteryPoller = scope.launch {
            while (isForeground && radioTransport.services != null) {
                lastBatteryAttemptMark = TimeSource.Monotonic.markNow()
                radioTransport.services?.let { live ->
                    readDeviceBattery { live.getBattery() }?.let {
                        lastBatterySuccessMark = TimeSource.Monotonic.markNow()
                        publishBattery(it)
                    }
                }
                delay(BATTERY_REFRESH_INTERVAL)
            }
        }
    }

    private fun clearCachedBatteryState() {
        batteryReading.value = null
        batteryOcvReading.value = OCVPreset.LI_ION.ocvArray
        lastBatterySuccessMark = null
        lastBatteryAttemptMark = null
    }

    internal suspend fun publishBattery(battery: BatteryInfo) {
        batteryReading.value = battery
        val ocv = runExceptionFallback({ OCVPreset.LI_ION.ocvArray }) {
            val d = (radioTransport.radioId ?: prefs.lastConnectedRadioId())
                ?.let { effectiveDeviceStore.fetchDeviceByRadioId(it) }
                ?: return@runExceptionFallback OCVPreset.LI_ION.ocvArray
            activeOcvArray(d.ocvPreset, d.customOCVArrayString).map(UInt::toInt)
        }
        batteryOcvReading.value = ocv
        val radioID = prefs.lastConnectedRadioId() ?: return
        val name = prefs.lastConnectedDeviceName() ?: return
        batteryPublishMutex.withLock {
            batteryNotifier?.evaluateBatteryThreshold(
                radioID,
                name,
                BatteryDisplay.percent(battery, ocv),
                BatteryDisplay.isBatteryPresent(battery),
            )
        }
    }

    private suspend fun readDeviceBattery(read: suspend () -> BatteryInfo): BatteryInfo? =
        runLoggedException(logger::warning, "Battery read failed", fallback = { null }) { read() }

    fun setAppActive(active: Boolean) {
        isForeground = active
        radioTransport.setAppActive(active)
        if (active && radioTransport.shouldMaintainConnectionService && !isActiveConnectionSimulator()) {
            serviceBridge.startConnectionService()
        }
    }

    private fun isActiveConnectionSimulator(): Boolean =
        radioTransport.currentHandle?.let(radioTransport.links::isSimulatorHandle) == true ||
            radioTransport.radioId?.let(radioTransport::isSimulatorDeviceId) == true

    internal suspend fun reconcileForeground(skipBatteryRefresh: Boolean = false) {
        radioTransport.checkWifiConnectionHealth()
        if (!skipBatteryRefresh && radioTransport.state.value.isReady) refreshBattery()
        if (radioTransport.state.value is RadioConnectionState.BondLost) surfacedBondLossMac = null
        if (!shouldRunForegroundWifiOrBleArm(
                canArmBleReconnect(radioTransport.state.value),
                radioTransport.isBleReconnectInProgress(),
            )
        ) {
            return
        }
        val wifi = prefs.lastConnectedReconnectRadioId()
            ?.let { effectiveDeviceStore.fetchDeviceByRadioId(it)?.endpoints }
            ?.let(DeviceSelectionFilter::primaryWifi)
        if (wifi != null) {
            suspendRunCatchingException {
                radioTransport.connectWifi(wifi.host, wifi.port, respectCooldown = true)
            }.onFailure {
                logger.warning(wifiForegroundReconnectFailedLine(it.message ?: it.toString()))
            }
        }
        if (bluetoothAdapterEnabled()) radioTransport.armBleReconnectIfWanted()
    }

    override suspend fun connect(target: PairingTarget) {
        when (target) {
            is PairingTarget.Ble -> connectBleTarget(target.mac)
            is PairingTarget.SavedRadio -> {
                val saved = listSavedDevices().firstOrNull { it.radioId == target.radioId }
                if (saved != null) {
                    connectSavedDevice(saved)
                } else {
                    connectionUi.presentConnectionFailure(null)
                }
            }
        }
    }

    private suspend fun connectBleTarget(mac: BleMac) {
        refreshCompanionAssociations()
        serviceBridge.startConnectionService()
        try {
            retireConnectionLinkSwitch()
            connectionUi.hideDisconnectedPill()
            runConnect({ presentConnectFailure(mac, it) }) {
                radioTransport.connectBle(mac, forceFullSync = true, forceReconnect = true)
            }
            syncCompanionPresence()
        } finally {
            stopServiceIfIdle()
        }
    }

    override suspend fun connectViaWiFi(host: String, port: Int) {
        serviceBridge.startConnectionService()
        try {
            retireConnectionLinkSwitch()
            connectionUi.hideDisconnectedPill()
            runConnect({ connectionUi.presentConnectionFailure(null) }) {
                radioTransport.connectWifi(host, port, forceFullSync = true)
            }
            syncCompanionPresence()
        } finally {
            stopServiceIfIdle()
        }
    }

    override suspend fun connectSimulator() {
        serviceBridge.seedDemoInlineImages()
        connectionUi.hideDisconnectedPill()
        runConnect({ connectionUi.presentConnectionFailure(null) }) { radioTransport.connectSimulator() }
        syncCompanionPresence()
    }

    override suspend fun reconnectLastDevice(): Boolean {
        val lastRadioId = prefs.lastConnectedReconnectRadioId() ?: return false
        serviceBridge.startConnectionService()
        return try {
            val reconnected = reconnectSavedLastDevice(lastRadioId)
            syncCompanionPresence()
            reconnected
        } finally {
            stopServiceIfIdle()
        }
    }

    private suspend fun reconnectSavedLastDevice(lastRadioId: Uuid): Boolean {
        if (radioTransport.isSimulatorDeviceId(lastRadioId)) {
            connectSimulator()
            return true
        }
        val saved = listSavedDevices().firstOrNull { it.radioId == lastRadioId } ?: return false
        saved.wifi?.let {
            connectViaWiFi(it.host, it.port)
            return true
        }
        val bleMac = saved.bleMac ?: return false
        connect(PairingTarget.Ble(bleMac))
        return true
    }

    override suspend fun lastDeviceName(): String? = prefs.lastConnectedDeviceName()

    override fun setPairingInProgress(inProgress: Boolean) {
        radioTransport.setPairingInProgress(inProgress)
    }

    override suspend fun noteWantsConnection() {
        radioTransport.noteWantsConnection()
        syncCompanionPresence()
        serviceBridge.startConnectionService()
    }

    override suspend fun disconnect() {
        retireConnectionLinkSwitch()
        radioTransport.disconnect()
        refreshDisconnectedPill(suppress = true)
        syncCompanionPresence()
        serviceBridge.stopConnectionService()
    }

    override suspend fun disconnectForPairing() {
        retireConnectionLinkSwitch()
        radioTransport.disconnectForPairing()
        refreshDisconnectedPill(suppress = false)
        syncCompanionPresence()
    }

    override suspend fun sendAdvert(flood: Boolean): SendAdvertShortcutOutcome =
        radioSettings?.value?.sendSelfAdvert(flood, allowLocationPrompt = true)
            ?: SendAdvertShortcutOutcome.NotConnected

    override fun launchConnection(work: suspend () -> Unit) {
        scope.launch { work() }
    }

    override suspend fun listSavedDevices(): List<SavedRadioDevice> {
        val pendingEraseIds = fetchPendingRadioEraseIds()
        return effectiveDeviceStore.fetchDevices()
            .filter { it.radioID !in pendingEraseIds }
            .mapNotNull { dto ->
                val endpoints = dto.endpoints
                if (!DeviceSelectionFilter.isConnectable(endpoints)) return@mapNotNull null
                SavedRadioDevice(
                    radioId = dto.radioID,
                    name = dto.nodeName,
                    wifi = DeviceSelectionFilter.primaryWifi(endpoints),
                    bleMac = DeviceSelectionFilter.bleMac(endpoints),
                    lastConnected = dto.lastConnected,
                )
            }
            .sortedByDescending { it.lastConnected }
    }

    override suspend fun lastConnectedRadioId(): Uuid? = prefs.lastConnectedReconnectRadioId()

    override suspend fun connectSavedDevice(device: SavedRadioDevice) {
        refreshCompanionAssociations()
        serviceBridge.startConnectionService()
        try {
            runConnect({ error ->
                connectionUi.presentSavedDeviceConnectFailure(
                    PairingTarget.SavedRadio(device.radioId),
                    classifySavedDeviceConnectError(error),
                )
            }) {
                device.wifi?.let {
                    radioTransport.connectWifi(it.host, it.port, forceFullSync = true)
                } ?: radioTransport.connectBle(
                    device.bleMac ?: error("Saved device is not connectable"),
                    forceFullSync = true,
                    forceReconnect = true,
                )
                syncCompanionPresence()
            }
        } finally {
            stopServiceIfIdle()
        }
    }

    override suspend fun deleteSavedDevice(radioId: Uuid) {
        val lifecycle = deviceLifecycle?.value
        if (lifecycle != null) {
            lifecycle.removeDevice(targetRadioId = radioId, deleteData = false)
            return
        }
        executeDeviceRemoval(
            targetRadioId = radioId,
            deleteData = false,
            radioTransport = radioTransport,
            deviceStore = effectiveDeviceStore,
            preferences = prefs,
            companionDevices = companionDevices,
            ioDispatcher = ioDispatcher,
            activePartition = activePartition?.value,
            navigation = navigation,
            serviceBridge = serviceBridge,
            shortcuts = shortcuts,
            onDataChanged = onContactsChanged,
            logger = logger,
        )
    }

    internal suspend fun ensureRadioCleanupObservers() {
        val host = radioTransport.rustHostProvider.awaitHost()
        val bridge = radioTransport.rustBridgeProvider.awaitBridge()
        if (rustPairingSettledJob?.isActive != true) {
            rustPairingSettledJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                bridge.pairingRemovalSettled.collect { settledId ->
                    refreshRadioCleanupFromHost(host, completedRadioId = settledId)
                    onContactsChanged()
                }
            }
        }
        if (rustEraseEventsJob?.isActive != true) {
            rustEraseEventsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                host.events.collect { event ->
                    val deferred = event as? PushEvent.RadioEraseDeferred ?: return@collect
                    refreshRadioCleanupFromHost(host, failedRadioId = deferred.radioId.toMc1Uuid())
                    onContactsChanged()
                }
            }
        }
        if (!rustPendingErasesResumed) {
            rustPendingErasesResumed = true
            scope.launch {
                refreshRadioCleanupFromHost(host)
                suspendRunCatching {
                    host.dispatch(FfiSessionAction.ResumePendingRadioErases(bridge.hasPairingRemovalHandler))
                }
                refreshRadioCleanupFromHost(host)
            }
        }
    }

    private suspend fun fetchPendingRadioEraseIds(): Set<Uuid> =
        radioTransport.rustHostProvider.awaitHost().runBlockingIo { it.fetchPendingRadioErases() }
            .mapTo(LinkedHashSet()) { it.radioId.toMc1Uuid() }
            .also { pendingEraseRadioIds.value = it }

    private suspend fun refreshRadioCleanupFromHost(
        host: RustRuntimeHost,
        failedRadioId: Uuid? = null,
        completedRadioId: Uuid? = null,
    ) = applyPendingRadioEraseRows(host.runBlockingIo { it.fetchPendingRadioErases() }, failedRadioId, completedRadioId)

    private fun applyPendingRadioEraseRows(
        rows: List<PendingRadioEraseDto>,
        failedRadioId: Uuid? = null,
        completedRadioId: Uuid? = null,
    ) {
        val pendingById = rows.associateBy { it.radioId.toMc1Uuid() }
        pendingEraseRadioIds.value = pendingById.keys
        mutableRadioCleanup.update { current ->
            val currentById = current.associateBy { it.radioId }
            val merged = LinkedHashMap<Uuid, RadioCleanupItem>()
            for ((id, row) in pendingById) {
                val state = if (id != failedRadioId && currentById[id]?.state == RadioCleanupState.RUNNING) {
                    RadioCleanupState.RUNNING
                } else {
                    RadioCleanupState.FAILED
                }
                merged[id] = RadioCleanupItem(id, row.radioName, state)
            }
            if (completedRadioId != null && completedRadioId !in merged) {
                currentById[completedRadioId]?.let {
                    merged[completedRadioId] = it.copy(state = RadioCleanupState.COMPLETED)
                }
            }
            merged.values.sortedWith(
                compareBy<RadioCleanupItem> { it.radioName.lowercase() }.thenBy { it.radioId.value },
            )
        }
    }

    fun launchRetryRadioCleanup(radioId: Uuid) {
        scope.launch { suspendRunCatching { retryRadioCleanup(radioId) } }
    }

    suspend fun retryRadioCleanup(radioId: Uuid) {
        mutableRadioCleanup.update { items ->
            items.map { if (it.radioId == radioId) it.copy(state = RadioCleanupState.RUNNING) else it }
        }
        val host = radioTransport.rustHostProvider.awaitHost()
        val bridge = radioTransport.rustBridgeProvider.awaitBridge()
        ensureRadioCleanupObservers()
        val beforeRows = host.runBlockingIo { it.fetchPendingRadioErases() }
        if (beforeRows.none { it.radioId.toMc1Uuid() == radioId }) {
            applyPendingRadioEraseRows(beforeRows, completedRadioId = radioId)
            onContactsChanged()
            return
        }
        if (bridge.hasPairingRemovalHandler) {
            coroutineScope {
                val settled = CompletableDeferred<Unit>()
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    bridge.pairingRemovalSettled.first { it == radioId }
                    settled.complete(Unit)
                }
                try {
                    host.dispatch(FfiSessionAction.ResumePendingRadioErases(pairingReady = true))
                    withTimeoutOrNull(HANDSHAKE_COMMAND_TIMEOUT) { settled.await() }
                } finally {
                    watcher.cancel()
                }
            }
        } else {
            host.dispatch(FfiSessionAction.ResumePendingRadioErases(pairingReady = false))
        }
        val afterRows = host.runBlockingIo { it.fetchPendingRadioErases() }
        val resolved = afterRows.none { it.radioId.toMc1Uuid() == radioId }
        applyPendingRadioEraseRows(afterRows, if (resolved) null else radioId, if (resolved) radioId else null)
        onContactsChanged()
    }

    internal suspend fun runLinkSwitch(target: TransportType) {
        val switchTask = scope.async {
            if (!linkSwitchMutex.tryLock()) return@async
            val job = currentCoroutineContext()[Job]
            linkSwitchJob = job
            var started: ActiveLinkSwitch? = null
            try {
                val active = captureLinkSwitch(target) ?: return@async
                started = active
                mutableActiveLinkSwitch.value = active
                val outcome = suspendRunCatching {
                    connectionUi.hideDisconnectedPill()
                    when (target) {
                        TransportType.BLUETOOTH ->
                            active.bluetoothMac?.let {
                                radioTransport.connectBle(it, forceFullSync = true, forceReconnect = true)
                            }
                        TransportType.WIFI ->
                            active.wifi?.displayHost?.let { h ->
                                radioTransport.connectWifi(h, active.wifi.port, forceFullSync = true)
                            }
                    }
                }
                outcome.onFailure { error ->
                    if (mutableActiveLinkSwitch.value == active) {
                        val alertTarget = when {
                            target == TransportType.BLUETOOTH && active.bluetoothMac != null ->
                                PairingTarget.Ble(active.bluetoothMac)
                            active.radioId != null -> PairingTarget.SavedRadio(active.radioId)
                            else -> null
                        }
                        if (alertTarget == null) {
                            connectionUi.presentConnectionFailure(null)
                        } else {
                            connectionUi.presentSavedDeviceConnectFailure(
                                alertTarget,
                                classifySavedDeviceConnectError(error),
                            )
                        }
                    }
                }
                val succeeded = outcome.isSuccess &&
                    radioTransport.currentTransportType == target &&
                    radioTransport.radioId == active.radioId
                val switchedRadio = radioTransport.radioId != null && radioTransport.radioId != active.radioId
                mutableActiveLinkSwitch.value = if (succeeded || switchedRadio) {
                    null
                } else {
                    active.copy(target = null)
                }
            } finally {
                if (started != null && mutableActiveLinkSwitch.value == started) {
                    mutableActiveLinkSwitch.value = started.copy(target = null)
                }
                if (linkSwitchJob === job) linkSwitchJob = null
                linkSwitchMutex.unlock()
            }
        }
        switchTask.await()
    }

    private suspend fun captureLinkSwitch(target: TransportType): ActiveLinkSwitch? {
        val gen = radioTransport.sessionGeneration
        val existing = mutableActiveLinkSwitch.value
        val linkUpOnTarget = radioTransport.state.value.isLinkUp && radioTransport.currentTransportType == target
        if (existing?.target != null || linkUpOnTarget) return null
        val savedFacts = connectionLinkDialFacts()
        val liveRadio = radioTransport.radioId
        val sameOwner = radioTransport.sessionGeneration == gen
        val sameRadio = if (liveRadio == null) {
            existing == null || savedFacts.radioId == null || existing.radioId == savedFacts.radioId
        } else {
            (existing?.radioId ?: savedFacts.radioId) == liveRadio
        }
        if (!sameOwner || !sameRadio) return null
        val probe = radioWifiLinkFactsProvider()
        val associated = radioTransport.state.value.isReady &&
            probe?.associated == true &&
            probe.isCurrent(liveRadio)
        if (existing == null && target == TransportType.WIFI && !associated) return null
        val wifiDial = existing?.wifi ?: captureConnectionWifiDial(
            radioTransport.currentTransportType,
            savedFacts.wifi,
            probe?.ipAddress.takeIf { associated },
        )
        val base = existing ?: ActiveLinkSwitch(
            previousTransport = radioTransport.currentTransportType ?: return null,
            target = target,
            hasBluetoothPeripheral = savedFacts.bluetoothMac != null,
            wifi = wifiDial,
            radioId = savedFacts.radioId ?: return null,
            bluetoothMac = savedFacts.bluetoothMac,
        )
        val canDial = if (target == TransportType.BLUETOOTH) {
            base.bluetoothMac != null
        } else {
            base.wifi?.canDial == true
        }
        return if (canDial) base.copy(target = target) else null
    }

    private suspend fun retireConnectionLinkSwitch() {
        mutableActiveLinkSwitch.value = null
        linkSwitchJob?.cancelAndJoin()
    }

    private fun reconcileLinkSwitchOnStateChange() {
        val liveRadio = radioTransport.radioId ?: return
        val current = mutableActiveLinkSwitch.value ?: return
        if (current.radioId != liveRadio || current.target == null) {
            mutableActiveLinkSwitch.value = null
        }
    }

    private suspend fun lastConnectedDevice(): DeviceDto? {
        val rid = radioTransport.radioId ?: prefs.lastConnectedRadioId() ?: return null
        return effectiveDeviceStore.fetchDeviceByRadioId(rid)
    }

    private suspend fun connectionLinkDialFacts(): ConnectionLinkDialFacts {
        val device = lastConnectedDevice() ?: return ConnectionLinkDialFacts(null, null, null)
        return ConnectionLinkDialFacts(
            device.radioID,
            DeviceSelectionFilter.bleMac(device.endpoints),
            DeviceSelectionFilter.primaryWifi(device.endpoints)
                ?.let { ConnectionLinkWifiDial(it.host, it.port) },
        )
    }

    override suspend fun removePairingForRetry(target: PairingTarget) = removeRetryMutex.withLock {
        when (target) {
            is PairingTarget.Ble -> {
                val device = effectiveDeviceStore.fetchDeviceByBluetoothAddress(target.mac)
                if (device != null) {
                    deleteSavedDevice(device.radioID)
                } else {
                    disassociateHandle(target.mac.formatted)
                }
            }
            is PairingTarget.SavedRadio -> {
                deleteSavedDevice(target.radioId)
            }
        }
        if (radioTransport.state.value !is RadioConnectionState.Disconnected || radioTransport.wantsConnection) {
            disconnect()
        }
    }

    private suspend fun disassociateHandle(handle: String) {
        radioTransport.withPairingSuspended {
            withContext(ioDispatcher) { companionDevices?.disassociate(handle) }
        }
    }

    override fun dismissAlert() = connectionUi.dismissAlert()

    override fun requestConnectPicker() = connectionUi.requestConnectPicker()

    override fun canDropOsBond(): Boolean = companionDevices?.canDropOsBond ?: false

    internal fun stopServiceIfIdle() {
        if (!radioTransport.shouldMaintainConnectionService) {
            serviceBridge.stopConnectionService()
        }
    }

    private suspend fun refreshCompanionAssociations() {
        val registry = companionDevices ?: return
        handleCompanionAssociationRemovals(withContext(ioDispatcher) { registry.refreshAssociationSnapshot() })
    }

    suspend fun syncCompanionPresence() {
        val registry = companionDevices ?: return
        val lastWantedBleHandle = prefs.lastConnectedDeviceHandle()
        val userDisconnected = intentStore.restore().isUserDisconnected
        withContext(ioDispatcher) {
            val handles = companionPresenceHandlesToObserve(
                associations = registry.associations(),
                lastWantedBleHandle = lastWantedBleHandle,
                userDisconnected = userDisconnected,
            )
            registry.syncObservedPresence(handles)
        }
    }

    fun onCompanionDeviceAppeared(handle: String?) {
        scope.launch {
            serviceBridge.withCompanionWakeLock {
                if (shouldStartConnectionOnRadioPresence(
                        appearedHandle = handle,
                        lastWantedBleHandle = prefs.lastConnectedDeviceHandle(),
                        userDisconnected = intentStore.restore().isUserDisconnected,
                    )
                ) {
                    val started = serviceBridge.startConnectionServiceAfterBoot()
                    if (!started) serviceBridge.postReconnectPromptNotification()
                }
            }
        }
    }

    fun watchCompanionAssociationRemovals() {
        val registry = companionDevices ?: return
        companionRemovalJob?.cancel()
        companionRemovalJob = scope.launch {
            registry.associationRemovals.collect { removed ->
                handleCompanionAssociationRemovals(removed)
            }
        }
    }

    private suspend fun handleCompanionAssociationRemovals(removed: List<CompanionAssociation>) {
        if (removed.isEmpty()) return
        val saved = listSavedDevices()
        for (association in removed) {
            val matchedRadioId = BleMac.parseOrNull(association.handle)
                ?.let { effectiveDeviceStore.fetchDeviceByBluetoothAddress(it)?.radioID }
                ?: savedDeviceMatchingCompanionHandle(saved, association.handle)?.radioId
            if (matchedRadioId != null) {
                deleteSavedDevice(matchedRadioId)
            }
        }
    }

    suspend fun regionAlreadySet(): Boolean = RegionSelectionStore.load(prefs) != null

    suspend fun hasCompletedOnboarding(): Boolean = prefs.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING) == true

    suspend fun suggestedOnboardingPath(
        locationPermissionDetermined: Boolean,
        notificationPermissionDetermined: Boolean,
        bluetoothPermissionDetermined: Boolean,
        regionAlreadySet: Boolean?,
    ): List<OnboardingStep> {
        val resolvedRegion = regionAlreadySet ?: regionAlreadySet()
        val pairedAccessoriesCount = companionDevices?.let { registry ->
            withContext(ioDispatcher) { registry.associations().size }
        } ?: 0
        return suggestedOnboardingPath(
            pairedAccessoriesCount = pairedAccessoriesCount,
            locationPermissionDetermined = locationPermissionDetermined,
            notificationPermissionDetermined = notificationPermissionDetermined,
            bluetoothPermissionDetermined = bluetoothPermissionDetermined,
            regionAlreadySet = resolvedRegion,
        )
    }

    internal suspend fun refreshDisconnectedPill(suppress: Boolean) = connectionUi.updateDisconnectedPillState(
        connectionState.value,
        prefs.lastConnectedReconnectRadioId()?.value,
        suppress,
    )

    internal suspend fun runConnect(present: suspend (Throwable) -> Unit, connect: suspend () -> Unit) {
        suspendRunCatching { connect() }.onFailure { present(it) }.getOrThrow()
    }

    private suspend fun presentConnectFailure(mac: BleMac, error: Throwable) {
        val target = PairingTarget.Ble(mac)
        val isSaved = isBluetoothUnauthorized(error) ||
            effectiveDeviceStore.fetchDeviceByBluetoothAddress(mac)
                ?.let { DeviceSelectionFilter.isConnectable(it.endpoints) } == true
        if (isSaved) {
            connectionUi.presentSavedDeviceConnectFailure(target, classifySavedDeviceConnectError(error))
            return
        }
        val pf = freshPairingFailure(target, error)
        if (pf != null) connectionUi.presentFreshPairingFailure(pf) else connectionUi.presentConnectionFailure(null)
    }

    suspend fun suggestedOnboardingPath(
        pairedAccessoriesCount: Int,
        locationPermissionDetermined: Boolean,
        notificationPermissionDetermined: Boolean,
        bluetoothPermissionDetermined: Boolean,
        regionAlreadySet: Boolean,
    ): List<OnboardingStep> = suggestedStartingPath(
        OnboardingResumeInputs(
            prefs.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING) ?: false,
            pairedAccessoriesCount,
            prefs.lastConnectedReconnectRadioId()?.value,
            locationPermissionDetermined,
            notificationPermissionDetermined,
            bluetoothPermissionDetermined,
            regionAlreadySet,
        ),
    )

    internal companion object {
        val BATTERY_REFRESH_INTERVAL = 120.seconds
        val BATTERY_FAILURE_BACKOFF = 60.seconds
    }
}

suspend fun AppSessionCoordinator.activate(): AutoReconnectDecision {
    radioTransport.activateRustLifecycle()
    ensureRadioCleanupObservers()
    if (intentStore.restore().isUserDisconnected) {
        refreshDisconnectedPill(suppress = true)
        return AutoReconnectDecision.SKIP_USER_DISCONNECTED
    }
    if (radioTransport.pairingInProgress) return AutoReconnectDecision.SKIP_PAIRING_IN_PROGRESS
    val lastRadioId = prefs.lastConnectedReconnectRadioId() ?: return AutoReconnectDecision.NOTHING_TO_RECONNECT
    intentStore.persist(ConnectionIntent.WantsConnection())
    return activateSavedRadio(lastRadioId)
}

private suspend fun AppSessionCoordinator.activateSavedRadio(lastRadioId: Uuid): AutoReconnectDecision {
    if (radioTransport.isSimulatorDeviceId(lastRadioId)) {
        val ok = runExceptionFallback({ false }) {
            radioTransport.connectSimulator()
            true
        }
        return if (ok) AutoReconnectDecision.RECONNECT_SIMULATOR else AutoReconnectDecision.NOTHING_TO_RECONNECT
    }
    val endpoints = deviceStore?.fetchDeviceByRadioId(lastRadioId)?.endpoints ?: emptyList()
    val wifi = DeviceSelectionFilter.primaryWifi(endpoints)
    val bleFallback = DeviceSelectionFilter.bleMac(endpoints)
        ?: prefs.lastConnectedDeviceHandle()?.let(BleMac::parseOrNull)
    val startedService = isForeground && (wifi != null || bleFallback != null)
    if (startedService) {
        serviceBridge.startConnectionService()
    }
    return try {
        val wifiOk = wifi != null &&
            runExceptionFallback({ false }) {
                radioTransport.connectWifi(wifi.host, wifi.port)
                true
            }
        val bleMac = if (wifiOk) null else bleFallback
        when {
            wifiOk -> AutoReconnectDecision.RECONNECT_WIFI
            bleMac != null -> {
                suspendRunCatchingException { radioTransport.activateLastBle(bleMac) }.onFailure { error ->
                    radioTransport.persistActivateReconnectFailure(bleMac.formatted, error)
                    radioTransport.armBleReconnectIfWanted()
                }
                AutoReconnectDecision.RECONNECT_BLE
            }
            wifi != null -> {
                radioTransport.armWifiReconnectIfWanted()
                AutoReconnectDecision.RECONNECT_WIFI
            }
            else -> AutoReconnectDecision.NOTHING_TO_RECONNECT
        }
    } finally {
        if (startedService) {
            stopServiceIfIdle()
        }
    }
}

suspend fun AppSessionCoordinator.onEnterForeground() {
    isForeground = true
    sessionToolWorkspaces.forEach { it.expireDeadline() }
    radioTransport.setAppActive(true)
    startBatteryPollerIfForeground()
    if (!intentStore.restore().isUserDisconnected) {
        reconcileForeground(skipBatteryRefresh = radioTransport.services != null)
    }
}

fun AppSessionCoordinator.onEnterBackground() {
    isForeground = false
    stopBatteryPoller()
    sessionToolWorkspaces.forEach(SessionToolWorkspace::pauseDiscoveryPolls)
    radioTransport.setAppActive(false)
    scope.launch { radioTransport.services?.remoteNodeService?.stopAllKeepAlives() }
}

suspend fun AppSessionCoordinator.beginLinkSwitch(target: TransportType) {
    runLinkSwitch(target)
}

internal fun freshPairingFailure(target: PairingTarget, error: Throwable): PairingFailure? = when (error) {
    is BondLostException ->
        PairingFailure.ConnectionFailed(target, isAuthenticationFailure = true)
    is MeshLinkConnectException,
    is CharacteristicNotFoundException,
    is NotificationsNotEnabledException,
    -> PairingFailure.ConnectionFailed(target, isAuthenticationFailure = false)
    else -> null
}
