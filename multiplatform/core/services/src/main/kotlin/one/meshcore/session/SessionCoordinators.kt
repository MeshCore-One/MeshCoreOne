package one.meshcore.session

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.AppBackupError
import one.meshcore.backup.BackupExportSuccessSummary
import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.SavedBackupDocument
import one.meshcore.backup.StagedBackup
import one.meshcore.backup.backupUserDefaultsSnapshot
import one.meshcore.backup.restoreInto
import one.meshcore.billing.BillingClient
import one.meshcore.billing.EntitlementReconciler
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.applyChannelSlotOccupantChanged
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.adoptOfflineScope
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.di.AppClock
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppLoggers
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.IoDispatcher
import one.meshcore.di.ListInvalidationBus
import one.meshcore.di.MainDispatcher
import one.meshcore.model.Uuid
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.clearQuickReplyChannelDrafts
import one.meshcore.prefs.PreferencesStore
import one.meshcore.runLoggedException
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.backup.RustBackupCoordinatorProvider
import one.meshcore.rust.backup.RustStagedBackup
import one.meshcore.rust.backup.toBackupImportResult
import one.meshcore.rust.backup.toImportPreview
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DeviceGpsState
import one.meshcore.settings.LocationSettingsSnapshot
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.SelfAdvertRadio
import one.meshcore.settings.deviceGpsState
import one.meshcore.suspendRunCatching
import one.meshcore.suspendRunCatchingException
import uniffi.mc1_ffi.FfiRadioWrite
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

interface ConnectionServiceBridge {
    fun startConnectionService() = Unit
    fun stopConnectionService() = Unit
    fun startConnectionServiceAfterBoot(): Boolean = false
    fun postReconnectPromptNotification() = Unit
    suspend fun withCompanionWakeLock(block: suspend () -> Unit) = block()
    suspend fun seedDemoInlineImages() = Unit
    fun scrubSensitiveExportCaches() = Unit

    object NoOp : ConnectionServiceBridge
}

interface PlatformShortcutsBridge {
    suspend fun refreshSendMessageShortcuts() = Unit
    suspend fun removeRadioShortcuts(radioId: Uuid, fallbackShortcutIds: List<String>) = Unit

    object NoOp : PlatformShortcutsBridge
}

interface CrashLogBridge {
    fun deletePendingCrashFile() = Unit
    fun readPendingCrashLogs(): List<DebugLogEntryDto> = emptyList()
    fun syncDebugLogCollectionMarker(enabled: Boolean) = Unit

    object NoOp : CrashLogBridge
}

data class BackupBuildInfo(val versionName: String, val buildNumber: String)

@SingleIn(AppScope::class)
class DefaultBackupCoordinator internal constructor(
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val clock: AppClock,
    private val rustBackupProvider: RustBackupCoordinatorProvider,
    private val preferences: PreferencesStore,
    private val radioTransport: Lazy<AndroidRadioTransport>,
    private val activePartition: Lazy<ActivePartitionTracker>,
    private val draftEditors: ChatDraftEditors,
    private val channels: AppRuntimeChannels,
    private val notificationCoordinator: NotificationCoordinator,
    private val listInvalidationBus: ListInvalidationBus,
    private val buildInfo: BackupBuildInfo,
    private val onRefreshUnread: suspend () -> Unit = {},
    private val shortcuts: PlatformShortcutsBridge = PlatformShortcutsBridge.NoOp,
) {
    @Inject
    constructor(
        @AppCoroutineScope appScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        @MainDispatcher mainDispatcher: CoroutineDispatcher,
        clock: AppClock,
        rustBackupProvider: RustBackupCoordinatorProvider,
        preferences: PreferencesStore,
        radioTransport: Lazy<AndroidRadioTransport>,
        activePartition: Lazy<ActivePartitionTracker>,
        draftEditors: ChatDraftEditors,
        channels: AppRuntimeChannels,
        notificationCoordinator: NotificationCoordinator,
        listInvalidationBus: ListInvalidationBus,
        buildInfo: BackupBuildInfo,
        appSessionCoordinator: Lazy<AppSessionCoordinator>,
        shortcuts: PlatformShortcutsBridge,
    ) : this(
        appScope = appScope,
        ioDispatcher = ioDispatcher,
        mainDispatcher = mainDispatcher,
        clock = clock,
        rustBackupProvider = rustBackupProvider,
        preferences = preferences,
        radioTransport = radioTransport,
        activePartition = activePartition,
        draftEditors = draftEditors,
        channels = channels,
        notificationCoordinator = notificationCoordinator,
        listInvalidationBus = listInvalidationBus,
        buildInfo = buildInfo,
        onRefreshUnread = { appSessionCoordinator.value.refreshUnread() },
        shortcuts = shortcuts,
    )

    private val logger = PersistentLogger(appScope, category = "BackupService")

    suspend fun exportBackup(
        saveDocument: suspend (suspend (String) -> Unit) -> SavedBackupDocument?,
    ): BackupExportSuccessSummary? {
        val rustBackup = rustBackupProvider.awaitBackupCoordinator()
        var exportedPreview: BackupImportPreview? = null
        val saved = saveDocument { outputPath ->
            val exportDate = clock.nowEpochSeconds()
            val userDefaults = preferences.backupUserDefaultsSnapshot()
            val manifest = rustBackup.exportToPath(
                outputPath = outputPath,
                exportDateEpochSeconds = exportDate,
                appVersion = buildInfo.versionName,
                appBuild = buildInfo.buildNumber,
                userDefaults = userDefaults,
            )
            exportedPreview = manifest.toImportPreview()
        } ?: return null
        return BackupExportSuccessSummary(
            filename = saved.filename,
            byteCount = saved.byteCount,
            preview = checkNotNull(exportedPreview),
        )
    }

    suspend fun importStagedBackup(staged: StagedBackup): BackupImportResult? {
        val transport = radioTransport.value
        if (transport.state.value.isRadioLinked) {
            throw AppBackupError.RadioConnected()
        }
        val rustStaged = staged as? RustStagedBackup
            ?: throw AppBackupError.InvalidFile("Staged backup handle is not a Rust backup")
        val rustBackup = rustBackupProvider.awaitBackupCoordinator()
        val localDefaults = preferences.backupUserDefaultsSnapshot()
        val output = rustBackup.commitHandle(rustStaged, localDefaults)
        val result = output.toBackupImportResult()
        var userDefaultsRestored = false
        withContext(NonCancellable) {
            withContext(ioDispatcher) {
                try {
                    val restored = output.userDefaults
                    if (restored != null) {
                        val written = restored.restoreInto(preferences) { message -> logger.warning(message) }
                        userDefaultsRestored = written.isNotEmpty()
                    }
                    if (result.channelSlotsAffected.isNotEmpty()) {
                        withContext(mainDispatcher) {
                            for ((radioID, slots) in result.channelSlotsAffected) {
                                applyChannelSlotOccupantChanged(
                                    radioID = radioID,
                                    indices = slots,
                                    draftEditors = draftEditors,
                                    registry = activePartition.value.threadCoordinatorRegistry(radioID),
                                    generations = channels.channelSlotGenerations,
                                    clearQuickReplyChannelDrafts = { radio, idx ->
                                        notificationCoordinator.clearQuickReplyChannelDrafts(radio, idx)
                                    },
                                )
                            }
                        }
                    }
                    if (transport.state.value is RadioConnectionState.Disconnected && transport.services == null) {
                        val currentRadio = preferences.lastConnectedRadioId()
                        val target = result.restoredDevices.firstOrNull()
                        if (target != null &&
                            (currentRadio == null || result.restoredDevices.none { it.radioId == currentRadio })
                        ) {
                            preferences.adoptOfflineScope(target.radioId, target.nodeName)
                        }
                    }
                    activePartition.value.resetAfterDataRestore()
                    onRefreshUnread()
                    shortcuts.refreshSendMessageShortcuts()
                    notificationCoordinator.updateBadge()
                } finally {
                    listInvalidationBus.notifyChanged()
                }
            }
        }
        return result.copy(userDefaultsRestored = userDefaultsRestored)
    }
}

@SingleIn(AppScope::class)
@OptIn(ExperimentalAtomicApi::class)
class BillingStartupCoordinator internal constructor(
    private val appScope: CoroutineScope,
    private val billingClient: Lazy<BillingClient>,
    private val entitlementReconciler: Lazy<EntitlementReconciler>,
    private val isBillingEnabled: Boolean,
    private val onWarning: (String) -> Unit,
) {
    @Inject
    constructor(
        @AppCoroutineScope appScope: CoroutineScope,
        billingClient: Lazy<BillingClient>,
        entitlementReconciler: Lazy<EntitlementReconciler>,
        ports: HostTransportCapabilities,
        appLoggers: AppLoggers,
    ) : this(
        appScope = appScope,
        billingClient = billingClient,
        entitlementReconciler = entitlementReconciler,
        isBillingEnabled = ports.isBillingEnabled,
        onWarning = { appLoggers.settingsLogger.warning(it) },
    )

    private val purchaseUpdatesCollectorStarted = AtomicBoolean(false)

    fun reconcileEntitlements() {
        if (!isBillingEnabled) return
        ensurePurchaseUpdatesCollectorStarted()
        appScope.launch {
            suspendRunCatchingException {
                entitlementReconciler.value.reconcile { billingClient.value.queryOwnedPurchases() }
            }.onFailure { error ->
                onWarning("Entitlement reconciliation failed: ${error::class.simpleName}")
            }
        }
    }

    fun ensurePurchaseUpdatesCollectorStarted() {
        if (!isBillingEnabled) return
        if (!purchaseUpdatesCollectorStarted.compareAndSet(expectedValue = false, newValue = true)) return
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            suspendRunCatchingException {
                billingClient.value.purchaseUpdates.collect { purchases ->
                    suspendRunCatchingException {
                        entitlementReconciler.value.apply(purchases)
                    }.onFailure { error ->
                        onWarning("Entitlement delivery apply failed: ${error::class.simpleName}")
                    }
                }
            }.onFailure { error ->
                purchaseUpdatesCollectorStarted.store(false)
                onWarning("Purchase updates collector stopped: ${error::class.simpleName}")
            }
        }
    }
}

suspend fun runSelfAdvertSend(send: suspend () -> Unit, logWarning: (String) -> Unit): SendAdvertShortcutOutcome =
    suspendRunCatching { send() }.fold(
        onSuccess = { SendAdvertShortcutOutcome.Sent },
        onFailure = { error ->
            logWarning("Self-advert failed: ${error.message ?: "unknown error"}")
            SendAdvertShortcutOutcome.Failed
        },
    )

class SessionSelfAdvertRadio(
    private val engine: RustRuntimeHost,
    private val resolveRadioId: suspend () -> String?,
    private val readLocationSettings: suspend () -> LocationSettingsSnapshot?,
    private val saveCoordinates: suspend (Double, Double) -> Unit,
) : SelfAdvertRadio {
    override suspend fun radioId(): String? = resolveRadioId()

    override suspend fun sharesLocationPublicly(): Boolean = readLocationSettings()?.shareLocationPublicly == true

    override suspend fun writeCoordinate(latitude: Double, longitude: Double) {
        saveCoordinates(latitude, longitude)
    }

    override suspend fun deviceGpsState(): DeviceGpsState = engine.deviceGpsState()

    override suspend fun enableDeviceGps() {
        engine.execOp { rt, c -> rt.setDeviceGpsEnabled(true, c) }
    }

    override suspend fun sendAdvertisement(flood: Boolean) =
        engine.applyRadioWrite(FfiRadioWrite.SendAdvertisement(flood))
}

suspend fun <T> runStartupStep(
    warning: (String) -> Unit,
    failure: String,
    fallback: () -> T,
    block: suspend () -> T,
): T = runLoggedException(warning, failure, fallback, block)

suspend fun runStartupStepsIndependently(
    warning: (String) -> Unit,
    failure: String,
    vararg steps: suspend () -> Unit,
) {
    steps.forEach { step ->
        runLoggedException(warning, failure, fallback = {}, block = step)
    }
}
