package one.meshcore.settings.ui

import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import one.meshcore.billing.BillingClient
import one.meshcore.billing.EntitlementReconciler
import one.meshcore.billing.EntitlementStore
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.session.DiagnosticsLogController
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.settings.DemoModeStore
import one.meshcore.theme.AppearancePreferencesStore

// Keep billing dependencies Lazy so sideload builds and startup never initialize Play Billing.
@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Suppress("LongParameterList")
class AppSupportFeedbackViewModel(
    val billingEnabled: Boolean = false,
    val demoModeStore: DemoModeStore? = null,
    val entitlementStore: EntitlementStore? = null,
    val billingClient: () -> BillingClient? = { null },
    val entitlementReconciler: () -> EntitlementReconciler? = { null },
    val exportDebugLogs: suspend () -> String = { "" },
    val clearDebugLogs: suspend () -> Unit = {},
    val debugLogCollectionEnabled: () -> Boolean = { false },
    val hasPendingCrashLogs: suspend () -> Boolean = { false },
    val enableDebugLogCollection: suspend () -> Boolean = { false },
    val disableDebugLogCollection: suspend () -> Unit = {},
    val appearancePreferences: AppearancePreferencesStore? = null,
) : ViewModel() {
    @Suppress("LongParameterList")
    @Inject
    constructor(
        platformPorts: HostTransportCapabilities,
        demoModeStore: DemoModeStore,
        entitlementStore: EntitlementStore,
        billingClient: Lazy<BillingClient>,
        entitlementReconciler: Lazy<EntitlementReconciler>,
        diagnosticsLogController: DiagnosticsLogController,
        appearancePreferences: AppearancePreferencesStore,
    ) : this(
        billingEnabled = platformPorts.isBillingEnabled,
        demoModeStore = demoModeStore,
        entitlementStore = entitlementStore,
        billingClient = { billingClient.value },
        entitlementReconciler = { entitlementReconciler.value },
        exportDebugLogs = diagnosticsLogController::exportDebugLogsText,
        clearDebugLogs = diagnosticsLogController::clearDebugLogs,
        debugLogCollectionEnabled = { DebugLogBuffer.isCollectionEnabled() },
        hasPendingCrashLogs = diagnosticsLogController::hasPendingCrashLogs,
        enableDebugLogCollection = diagnosticsLogController::enableDebugLogCollection,
        disableDebugLogCollection = diagnosticsLogController::disableDebugLogCollection,
        appearancePreferences = appearancePreferences,
    )
}
