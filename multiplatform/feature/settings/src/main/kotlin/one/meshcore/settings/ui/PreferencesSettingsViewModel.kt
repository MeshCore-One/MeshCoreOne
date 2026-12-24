package one.meshcore.settings.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.battery.LowBatteryAlertPolicy
import one.meshcore.billing.EntitlementStore
import one.meshcore.connection.RadioCleanupItem
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.model.Uuid
import one.meshcore.notification.StoredNotificationPreferences
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.settings.ChatDisplayPreferencesStore
import one.meshcore.settings.TranslationTargetPreferencesStore
import one.meshcore.theme.AppearancePreferencesStore

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Suppress("LongParameterList")
class PreferencesSettingsViewModel internal constructor(
    val notificationPreferences: StoredNotificationPreferences? = null,
    val isNotificationsAuthorized: () -> Boolean = { true },
    val chatDisplayPreferences: ChatDisplayPreferencesStore? = null,
    val appearancePreferences: AppearancePreferencesStore? = null,
    val entitlementStore: EntitlementStore? = null,
    val billingEnabled: Boolean = false,
    val translationTargetPreferences: TranslationTargetPreferencesStore? = null,
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val quickRepliesStore: QuickRepliesStore? = null,
    val radioCleanup: StateFlow<List<RadioCleanupItem>> = MutableStateFlow(emptyList()),
    val onRetryRadioCleanup: (Uuid) -> Unit = {},
) : ViewModel() {
    @Inject
    constructor(
        notificationPreferences: StoredNotificationPreferences,
        platformPorts: HostTransportCapabilities,
        chatDisplayPreferences: ChatDisplayPreferencesStore,
        appearancePreferences: AppearancePreferencesStore,
        entitlementStore: EntitlementStore,
        translationTargetPreferences: TranslationTargetPreferencesStore,
        mapDisplayPreferences: MapDisplayPreferencesStore,
        quickRepliesStore: QuickRepliesStore,
        appSession: AppSessionCoordinator,
    ) : this(
        notificationPreferences = notificationPreferences,
        isNotificationsAuthorized = platformPorts::isNotificationsAuthorized,
        chatDisplayPreferences = chatDisplayPreferences,
        appearancePreferences = appearancePreferences,
        entitlementStore = entitlementStore,
        billingEnabled = platformPorts.isBillingEnabled,
        translationTargetPreferences = translationTargetPreferences,
        mapDisplayPreferences = mapDisplayPreferences,
        quickRepliesStore = quickRepliesStore,
        radioCleanup = appSession.radioCleanup,
        onRetryRadioCleanup = appSession::launchRetryRadioCleanup,
    )

    fun setLowBatteryThreshold(threshold: Int) {
        val prefs = notificationPreferences ?: return
        val normalized = LowBatteryAlertPolicy.normalizedThreshold(threshold)
        viewModelScope.launch {
            prefs.setLowBatteryThreshold(normalized)
        }
    }
}
