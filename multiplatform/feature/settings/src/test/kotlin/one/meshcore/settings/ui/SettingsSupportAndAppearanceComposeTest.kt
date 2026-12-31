package one.meshcore.settings.ui

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import one.meshcore.battery.LowBatteryAlertPolicy
import one.meshcore.billing.EntitlementStore
import one.meshcore.billing.StoreCatalog
import one.meshcore.connection.RadioConnectionState
import one.meshcore.core.resources.R
import one.meshcore.notification.StoredNotificationPreferences
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.theme.AppearancePreferencesStore
import one.meshcore.theme.ThemeRegistry
import one.meshcore.uitesting.TestLifecycleOwner
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1200dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class SettingsSupportAndAppearanceComposeTest {
    @Test
    fun settingsHubSurfacesSupportAtTopAndUpdatesSupporterSubtitle() = runComposeUiTest {
        val entitlements = EntitlementStore()
        val vm = SettingsHubScreenViewModel(
            connectionState = MutableStateFlow(RadioConnectionState.Disconnected.Idle),
            billingEnabled = true,
            entitlementStore = entitlements,
        )
        lateinit var supportTitle: String
        lateinit var defaultSub: String
        lateinit var supporterSub: String
        setContent {
            supportTitle = stringResource(R.string.settings_support_title)
            defaultSub = stringResource(R.string.settings_support_row_subtitle)
            supporterSub = stringResource(R.string.settings_support_row_supporter_subtitle)
            CompositionLocalProvider(LocalLifecycleOwner provides TestLifecycleOwner()) {
                SavedRegionsTheme {
                    SettingsHubList(
                        viewModel = vm,
                        selected = null,
                        onSelect = {},
                        listState = LazyListState(),
                    )
                }
            }
        }
        assertEquals(1, onAllNodesWithText(supportTitle).fetchSemanticsNodes().size)
        onNodeWithText(defaultSub).assertExists()

        entitlements.grant(StoreCatalog.THEME_BUNDLE)
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) {
            onAllNodesWithText(supporterSub).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun appearanceLivePreviewAuditionsLockedDarkOnlyThemeAndExitsOnDefault() = runComposeUiTest {
        val prefs = InMemoryPreferencesStore()
        val scope = CoroutineScope(SupervisorJob())
        val store = AppearancePreferencesStore(prefs, scope)
        val entitlements = EntitlementStore().apply { markAuthoritative() }
        lateinit var lightLabel: String
        lateinit var systemLabel: String
        lateinit var emberLabel: String
        lateinit var defaultLabel: String
        lateinit var darkOnlyLabel: String
        lateinit var previewBadge: String
        lateinit var emberSampleDesc: String
        lateinit var defaultSampleDesc: String
        lateinit var lockedHint: String
        setContent {
            lightLabel = stringResource(R.string.settings_appearance_scheme_light)
            systemLabel = stringResource(R.string.settings_appearance_scheme_system)
            emberLabel = stringResource(R.string.settings_support_theme_ember)
            defaultLabel = stringResource(R.string.settings_support_theme_default)
            darkOnlyLabel = stringResource(R.string.settings_appearance_preview_dark_only)
            previewBadge = stringResource(R.string.settings_appearance_preview_badge)
            lockedHint = stringResource(R.string.settings_appearance_accessibility_theme_card_locked_hint)
            emberSampleDesc = stringResource(
                R.string.settings_appearance_preview_accessibility_sample_label,
                emberLabel,
            )
            defaultSampleDesc = stringResource(
                R.string.settings_appearance_preview_accessibility_sample_label,
                defaultLabel,
            )
            CompositionLocalProvider(LocalLifecycleOwner provides TestLifecycleOwner()) {
                SavedRegionsTheme {
                    AppearanceSettingsScreen(
                        store = store,
                        entitlements = entitlements,
                        onPurchaseMoreThemes = {},
                        billingEnabled = true,
                        modifier = Modifier.width(320.dp),
                    )
                }
            }
        }
        onNodeWithContentDescription(defaultSampleDesc).assertExists()
        assertEquals(
            lockedHint,
            onNodeWithText(emberLabel).fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.label,
        )
        onNodeWithText(emberLabel).performClick()

        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) {
            onAllNodesWithContentDescription(emberSampleDesc).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("default", store.selectedThemeId.value)
        assertNull(
            onNodeWithText(emberLabel).fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.label,
        )
        onNodeWithText(previewBadge).assertExists()
        onNodeWithText("$emberLabel · $darkOnlyLabel").assertExists()
        onNodeWithText(lightLabel).assertIsNotEnabled()
        onNodeWithText(systemLabel).assertIsNotEnabled()

        onNodeWithText(defaultLabel).performClick()
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) {
            onAllNodesWithContentDescription(defaultSampleDesc).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(
            lockedHint,
            onNodeWithText(emberLabel).fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.label,
        )
    }

    @Test
    fun themePreviewSheetHidesUnlockButtonWhenBundlePendingAndRendersSpruceOnCompactWidth() = runComposeUiTest {
        lateinit var spruceLabel: String
        lateinit var dualModeLabel: String
        lateinit var pendingLabel: String
        lateinit var unlockNoPriceLabel: String
        setContent {
            spruceLabel = stringResource(R.string.settings_support_theme_spruce)
            dualModeLabel = stringResource(R.string.settings_appearance_preview_dual_mode)
            pendingLabel = stringResource(R.string.settings_support_pending_button)
            unlockNoPriceLabel = stringResource(R.string.settings_appearance_preview_unlock_button_no_price)
            SavedRegionsTheme {
                ThemePreviewSheet(
                    theme = ThemeRegistry.byId("spruce"),
                    displayPrice = "$4.99",
                    isOwned = false,
                    isPurchasing = false,
                    isPending = true,
                    purchaseEnabled = true,
                    useDark = false,
                    onPurchaseBundle = {},
                    onDismiss = {},
                    modifier = Modifier.width(320.dp),
                )
            }
        }
        onNodeWithText(spruceLabel).assertExists()
        onNodeWithText(dualModeLabel).assertExists()
        onNodeWithText(pendingLabel).assertExists()
        assertTrue(onAllNodesWithText(unlockNoPriceLabel, substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun notificationSettingsShowsDiscreteLowBatteryThresholdsAndUpdatesSelection() = runComposeUiTest {
        val prefs = StoredNotificationPreferences(InMemoryPreferencesStore()) { 0.0 }
        val selected = mutableListOf<Int>()
        lateinit var alertAtLabel: String
        lateinit var lowBatteryLabel: String
        setContent {
            alertAtLabel = stringResource(R.string.settings_notifications_low_battery_threshold)
            lowBatteryLabel = stringResource(R.string.settings_notifications_low_battery)
            CompositionLocalProvider(LocalLifecycleOwner provides TestLifecycleOwner()) {
                SavedRegionsTheme {
                    NotificationSettingsScreen(
                        preferences = prefs,
                        onSetLowBatteryThreshold = { selected += it },
                        modifier = Modifier.width(320.dp),
                    )
                }
            }
        }
        onNodeWithText(alertAtLabel).assertExists()
        onNodeWithText(alertAtLabel).performClick()

        for (step in LowBatteryAlertPolicy.ALLOWED_THRESHOLDS) {
            onNode(hasText(formatLowBatteryThreshold(step)) and hasAnyAncestor(isPopup())).assertExists()
        }
        onNode(hasText(formatLowBatteryThreshold(5)) and hasAnyAncestor(isPopup())).performClick()
        assertEquals(listOf(5), selected)

        onNodeWithText(lowBatteryLabel).performClick()
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) {
            onAllNodesWithText(alertAtLabel).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun supportSettingsOpensThemePreviewSheetFromThemePreviewCardTap() = runComposeUiTest {
        lateinit var spruceLabel: String
        lateinit var lockedSpruceDesc: String
        lateinit var dualModeLabel: String
        setContent {
            spruceLabel = stringResource(R.string.settings_support_theme_spruce)
            lockedSpruceDesc = stringResource(
                R.string.settings_support_accessibility_theme_card_locked_label,
                spruceLabel,
            )
            dualModeLabel = stringResource(R.string.settings_appearance_preview_dual_mode)
            CompositionLocalProvider(LocalLifecycleOwner provides TestLifecycleOwner()) {
                SavedRegionsTheme {
                    SupportSettingsScreen(
                        entitlements = EntitlementStore().apply { markAuthoritative() },
                        modifier = Modifier.width(320.dp),
                    )
                }
            }
        }
        onNodeWithContentDescription(lockedSpruceDesc).performClick()
        waitUntil(timeoutMillis = SETTINGS_PUBLISH_WAIT_MS) {
            onAllNodesWithText(dualModeLabel).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
