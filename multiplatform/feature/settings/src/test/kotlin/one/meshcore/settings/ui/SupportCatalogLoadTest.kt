package one.meshcore.settings.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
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
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.battery.LowBatteryAlertPolicy
import one.meshcore.billing.EntitlementStore
import one.meshcore.billing.ProductDetails
import one.meshcore.billing.ProductQueryResult
import one.meshcore.billing.PurchaseQueryResult
import one.meshcore.billing.PurchaseResult
import one.meshcore.billing.StoreCatalog
import one.meshcore.connection.RadioConnectionState
import one.meshcore.core.resources.R
import one.meshcore.navigation.SettingsDestination
import one.meshcore.notification.StoredNotificationPreferences
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.settings.ManualRadioParams
import one.meshcore.settings.NodesAutoAddSnapshot
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.RadioPresets
import one.meshcore.settings.SettingsHubSnapshot
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.theme.AppearancePreferencesStore
import one.meshcore.theme.ThemeRegistry
import one.meshcore.uitesting.TestLifecycleOwner
import one.meshcore.uitesting.ui.testing.runSizedComposeUiTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RadioPresetWriteTest {
    @Test
    fun aPresetApplyWritesTheFullSnapshot() = runTest {
        val preset = RadioPresets.all.first()
        val harness = PresetHarness(repeatEnabled = false)
        launchRadioPresetApply(presetScope(), harness.request(preset))
        advanceUntilIdle()

        assertEquals(preset.id, harness.snapshot?.appliedRadioPresetID)
        assertEquals(preset.frequencyKHz, harness.snapshot?.frequencyKHz)
        assertEquals(preset.bandwidthHz, harness.snapshot?.bandwidthHz)
        assertEquals(1, harness.otherReads)
        assertEquals(listOf<String?>(null), harness.errors)
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.flight)
    }

    @Test
    fun aRepeatPresetApplyWritesOnlyTheFrequency() = runTest {
        val preset = RadioPresets.all.first()
        val harness = PresetHarness(repeatEnabled = true)
        launchRadioPresetApply(presetScope(), harness.request(preset))
        advanceUntilIdle()

        assertEquals(preset.frequencyKHz, harness.snapshot?.frequencyKHz)
        assertEquals(ORIGINAL_BANDWIDTH_HZ, harness.snapshot?.bandwidthHz)
        assertNull(harness.snapshot?.appliedRadioPresetID)
        assertEquals(0, harness.otherReads)
        assertEquals(1, harness.repeatApplies)
        assertEquals(0, harness.applies)
    }

    @Test
    fun aPresetApplyExceptionReportsTheSettingsText() = runTest {
        val harness = PresetHarness(apply = { throw IllegalArgumentException("bad preset") })
        launchRadioPresetApply(presetScope(), harness.request(RadioPresets.all.first()))
        advanceUntilIdle()

        assertEquals(listOf(null, "bad preset"), harness.errors)
        assertFalse(harness.alert.isPresented)
        assertNull(harness.snapshot)
        assertEquals(listOf(true, false), harness.flight)
    }

    @Test
    fun aRetryablePresetApplyShowsTheAlert() = runTest {
        val harness = PresetHarness(apply = { throw IllegalStateException("No radio connected") })
        launchRadioPresetApply(presetScope(), harness.request(RadioPresets.all.first()))
        advanceUntilIdle()

        assertTrue(harness.alert.isPresented)
        assertEquals("No radio connected", harness.alert.message)
        assertEquals(listOf<String?>(null), harness.errors)
        assertNull(harness.snapshot)
        assertEquals(listOf(true, false), harness.flight)
    }

    @Test
    fun aCancelledPresetApplyPropagatesAndLeavesTheSnapshot() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = PresetHarness(apply = { throw cancelled })
        val scope = presetScope()
        launchRadioPresetApply(scope, harness.request(RadioPresets.all.first()))
        val child = scope.coroutineContext[Job]!!.children.single()
        var cause: Throwable? = null
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertEquals(listOf<String?>(null), harness.errors)
        assertFalse(harness.alert.isPresented)
        assertNull(harness.snapshot)
        assertEquals(listOf(true, false), harness.flight)
    }

    @Test
    fun manualApplyRoundsFrequencyAndBandwidthWithoutOneKhzDrift() {
        val base = RadioDeviceSnapshot(
            frequencyKHz = 910_525L,
            bandwidthHz = 62_500L,
            spreadingFactor = 7,
            codingRate = 5,
            txPower = 20,
        )
        val cases = listOf(
            Triple(910.29, 62.5, 910_290L to 62_500L),
            Triple(910.525, 62.5, 910_525L to 62_500L),
            Triple(915.125, 31.25, 915_125L to 31_250L),
            Triple(869.525, 10.4, 869_525L to 10_400L),
            Triple(906.875, 7.8, 906_875L to 7_800L),
        )
        cases.forEach { (freqMHz, bwKHz, expected) ->
            val updated = radioSnapshotAfterManualApply(
                base,
                ManualRadioParams(
                    frequencyMHz = freqMHz,
                    bandwidthKHz = bwKHz,
                    spreadingFactor = 7,
                    codingRate = 5,
                    txPower = 20,
                ),
            )
            assertEquals(expected.first, updated.frequencyKHz, "frequency drift for $freqMHz MHz")
            assertEquals(expected.second, updated.bandwidthHz, "bandwidth drift for $bwKHz kHz")
        }
    }

    @Test
    fun repeatToggleUpdatesFrequencyOptimisticallyAndRestoresPreRepeatFrequency() {
        val originalFreq = 910_525L
        val expectedRepeatFreq = RadioPresets.nearestRepeatPreset(originalFreq)!!.frequencyKHz
        val initial = RadioDeviceSnapshot(
            frequencyKHz = originalFreq,
            bandwidthHz = 62_500L,
            spreadingFactor = 7,
            codingRate = 5,
            clientRepeat = false,
        )
        val enabled = radioSnapshotAfterRepeatToggle(initial, enabled = true)!!
        assertTrue(enabled.clientRepeat)
        assertEquals(expectedRepeatFreq, enabled.frequencyKHz)
        assertEquals(originalFreq, enabled.preRepeatFrequencyKHz)

        val disabled = radioSnapshotAfterRepeatToggle(enabled, enabled = false)!!
        assertFalse(disabled.clientRepeat)
        assertEquals(originalFreq, disabled.frequencyKHz)
    }
}

private const val ORIGINAL_BANDWIDTH_HZ = 125_000L

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.presetScope(
    handler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, _ -> },
): CoroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + handler)

private class PresetHarness(private val repeatEnabled: Boolean = false, private val apply: suspend () -> Unit = {}) {
    val alert = RetryAlertState()
    val errors = mutableListOf<String?>()
    val flight = mutableListOf<Boolean>()
    var snapshot: RadioDeviceSnapshot? = null
    var applies = 0
    var repeatApplies = 0
    var otherReads = 0

    fun request(preset: one.meshcore.settings.RadioPreset): RadioPresetWrite = RadioPresetWrite(
        preset = preset,
        repeatEnabled = repeatEnabled,
        inFlight = false,
        snapshot = RadioDeviceSnapshot(
            frequencyKHz = 1L,
            bandwidthHz = ORIGINAL_BANDWIDTH_HZ,
            spreadingFactor = 7,
            codingRate = 5,
        ),
        onApplyPreset = {
            applies += 1
            apply()
        },
        onApplyRepeatPreset = {
            repeatApplies += 1
            apply()
        },
        otherParamsProvider = {
            otherReads += 1
            null
        },
        onInFlight = { flight += it },
        onError = { errors += it },
        onSnapshot = { snapshot = it },
        onOtherParams = {},
        settingsErrorText = { it.message ?: "settings failed" },
        retryAlert = alert,
        onMaxRetriesExceeded = {},
    )
}

class RegionManagementEmptyIconTest {
    @Test
    fun filterKeepsMatchingNamesIgnoreCase() {
        val regions = listOf("Bay Area", "EU", "Private")
        assertEquals(listOf("Bay Area"), filteredKnownRegions(regions, "bay"))
        assertEquals(regions, filteredKnownRegions(regions, "  "))
    }

    @Test
    fun filterMatchesAnAccentedRegionWithoutTheAccent() {
        val regions = listOf("São Paulo", "Bay Area")
        assertEquals(listOf("São Paulo"), filteredKnownRegions(regions, "sao"))
        assertEquals(emptyList(), filteredKnownRegions(regions, "munich"))
    }

    @Test
    fun pickerMatchesAnAccentedNameWithoutTheAccent() {
        val options = listOf("BR-SP" to "São Paulo", "US-CA" to "California")
        assertEquals(listOf("BR-SP" to "São Paulo"), filteredRegionPickerOptions(options, "sao"))
        assertEquals(options, filteredRegionPickerOptions(options, ""))
        assertEquals(emptyList(), filteredRegionPickerOptions(options, "munich"))
    }

    @Test
    fun aPersistedRegionImmediatelyAppearsInTheDisplayedList() {
        assertEquals(
            listOf("Bay Area", "EU"),
            regionManagementRegionsAfterAdd(listOf("EU"), "Bay Area"),
        )
        assertEquals(
            listOf("EU"),
            regionManagementRegionsAfterAdd(listOf("EU"), "EU"),
        )
    }

    @Test
    fun aRemovedRegionImmediatelyLeavesTheDisplayedList() {
        assertEquals(
            listOf("EU"),
            regionManagementRegionsAfterRemove(listOf("Bay Area", "EU"), "Bay Area"),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h4000dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class SavedRegionsPublicationTest {
    @Test
    fun advancedShowsRegionsPublishedAfterTheFirstVisit() = runSizedComposeUiTest(size = PAGE_SIZE) {
        val updates = MutableStateFlow(emptyList<String>())
        lateinit var floodHeader: String
        setContent {
            floodHeader = stringResource(R.string.settings_default_flood_scope_header)
            SavedRegionsTheme {
                AdvancedSettingsScreen(
                    viewModel = savedRegionsViewModel(knownRegionsUpdates = updates),
                    onOpenRegionManagement = {},
                    modifier = pageModifier(),
                )
            }
        }
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) { placed(floodHeader).isNotEmpty() }
        assertTrue(placed(REGION_NORTH).isEmpty(), "North was visible before publication")
        assertTrue(placed(REGION_SOUTH).isEmpty(), "South was visible before publication")
        updates.value = listOf(REGION_NORTH, REGION_SOUTH)
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) {
            placed(REGION_NORTH).isNotEmpty() && placed(REGION_SOUTH).isNotEmpty()
        }
    }

    @Test
    fun manageRegionsShowsRegionsPublishedAfterTheFirstVisit() = runSizedComposeUiTest(size = PAGE_SIZE) {
        val updates = MutableStateFlow(emptyList<String>())
        lateinit var emptyTitle: String
        setContent {
            emptyTitle = stringResource(R.string.chats_channel_info_region_no_regions)
            SavedRegionsTheme {
                ConnectionLinkTestHost(knownRegionsUpdates = updates) {
                    SettingsHubDetail(
                        selected = SettingsDestination.Device.RegionManagement,
                        innerPadding = PaddingValues(),
                        onSelect = {},
                    )
                }
            }
        }
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) { placed(emptyTitle).isNotEmpty() }
        assertTrue(placed(REGION_NORTH).isEmpty(), "North was visible before publication")
        updates.value = listOf(REGION_NORTH, REGION_SOUTH)
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) {
            placed(REGION_NORTH).isNotEmpty() && placed(REGION_SOUTH).isNotEmpty()
        }
    }

    @Test
    fun missingPublicationKeepsTheCallerList() = runSizedComposeUiTest(size = PAGE_SIZE) {
        lateinit var floodHeader: String
        setContent {
            floodHeader = stringResource(R.string.settings_default_flood_scope_header)
            SavedRegionsTheme {
                AdvancedSettingsScreen(
                    viewModel = savedRegionsViewModel(regions = { listOf(REGION_NORTH) }),
                    onOpenRegionManagement = {},
                    modifier = pageModifier(),
                )
            }
        }
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) {
            placed(floodHeader).isNotEmpty() && placed(REGION_NORTH).isNotEmpty()
        }
        assertTrue(placed(REGION_SOUTH).isEmpty(), "South appeared without a published list")
    }

    private fun ComposeUiTest.placed(label: String) =
        onAllNodesWithText(label, useUnmergedTree = true).fetchSemanticsNodes()
            .filter { it.boundsInRoot.height > 0f && it.boundsInRoot.width > 0f }
}

@Composable
private fun SavedRegionsTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalDensity provides Density(DENSITY_ONE)) {
        MaterialTheme(content = content)
    }
}

private fun pageModifier(): Modifier = Modifier.width(ROW_WIDTH_DP.dp).height(PAGE_HEIGHT_DP.dp)

private fun savedRegionsViewModel(
    regions: () -> List<String> = { emptyList() },
    knownRegionsUpdates: StateFlow<List<String>>? = null,
): AdvancedSettingsViewModel {
    val snapshot = SettingsHubSnapshot(
        device = DeviceSettingsSnapshots(
            radio = RadioDeviceSnapshot(
                frequencyKHz = 910_000,
                bandwidthHz = 250_000,
                spreadingFactor = 10,
                codingRate = 5,
                firmwareVersion = FLOOD_SCOPE_FIRMWARE,
            ),
            nodesAutoAdd = NodesAutoAddSnapshot(
                manualAddContacts = true,
                autoAddConfig = 0,
                autoAddMaxHops = 0,
                firmwareVersionString = "1.14.0",
            ),
        ),
    )
    return AdvancedSettingsViewModel(
        connectionState = MutableStateFlow(RadioConnectionState.Ready("test")),
        initialSettingsState = snapshot,
        settingsStateUpdates = MutableStateFlow(snapshot),
        knownRegions = regions,
        knownRegionsUpdates = knownRegionsUpdates,
    )
}

private const val DENSITY_ONE = 1f
private const val ROW_WIDTH_DP = 400
private const val PAGE_HEIGHT_DP = 3200
private const val FLOOD_SCOPE_FIRMWARE = 11
private const val PUBLISH_WAIT_MS = 2_000L
private const val REGION_NORTH = "North"
private const val REGION_SOUTH = "South"
private val PAGE_SIZE = Size(800f, 4000f)

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsWriteLaunchTest {
    @Test
    fun aWriteClearsErrorTogglesBusyAndRunsCommit() = runTest {
        val h = WriteHarness()
        val scope = writeScope()
        scope.launchAppliedSettingsWrite(
            callbacks = h.host,
            onBusy = { h.busy += it },
            onApplied = { h.applied += it },
            retry = {},
        ) {
            h.writes += 1
        }
        advanceUntilIdle()

        assertEquals(1, h.writes)
        assertEquals(listOf(false, true), h.applied)
        assertEquals(listOf<String?>(null), h.errors)
        assertFalse(h.alert.isPresented)
        assertEquals(listOf(true, false), h.busy)
    }

    @Test
    fun inFlightGuardSkipsSecondWrite() = runTest {
        val h = WriteHarness()
        writeScope().launchSettingsWrite(
            callbacks = h.host,
            inFlight = true,
            onBusy = { h.busy += it },
            onRetry = {},
        ) {
            h.writes += 1
        }
        advanceUntilIdle()

        assertEquals(0, h.writes)
        assertTrue(h.busy.isEmpty())
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun aNonRetryableFailureReportsErrorWithoutShowingAlert() = runTest {
        val h = WriteHarness()
        writeScope().launchSettingsWrite(
            callbacks = h.host,
            onBusy = { h.busy += it },
            onRetry = {},
        ) {
            throw IllegalArgumentException("bad value")
        }
        advanceUntilIdle()

        assertEquals(listOf(null, "bad value"), h.errors)
        assertFalse(h.alert.isPresented)
        assertEquals(listOf(true, false), h.busy)
    }

    @Test
    fun aRetryableFailureShowsAlertAndMaxRetriesNotifiesHost() = runTest {
        val h = WriteHarness()
        val scope = writeScope()
        fun runOnce() {
            scope.launchSettingsWrite(
                callbacks = h.host,
                onBusy = { h.busy += it },
                onRetry = ::runOnce,
            ) {
                throw IllegalStateException("No radio connected")
            }
        }
        runOnce()
        advanceUntilIdle()

        assertTrue(h.alert.isPresented)
        assertEquals("No radio connected", h.alert.message)
        assertEquals(listOf<String?>(null), h.errors)
        h.alert.retry()
        advanceUntilIdle()
        h.alert.retry()
        advanceUntilIdle()
        assertTrue(h.alert.isMaxRetriesExceeded)
        h.alert.acknowledgeMax()
        assertEquals(1, h.maxRetriesCalls)
    }

    @Test
    fun cancellationPropagatesAndClearsBusy() = runTest {
        val cancelled = CancellationException("superseded")
        val h = WriteHarness()
        val scope = writeScope()
        scope.launchSettingsWrite(
            callbacks = h.host,
            onBusy = { h.busy += it },
            onRetry = {},
        ) {
            throw cancelled
        }
        val child = scope.coroutineContext[Job]!!.children.single()
        var cause: Throwable? = null
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertEquals(listOf<String?>(null), h.errors)
        assertFalse(h.alert.isPresented)
        assertEquals(listOf(true, false), h.busy)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.writeScope(): CoroutineScope = CoroutineScope(
    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> },
)

private class WriteHarness {
    val alert = RetryAlertState()
    val errors = mutableListOf<String?>()
    val busy = mutableListOf<Boolean>()
    val applied = mutableListOf<Boolean>()
    var writes = 0
    var maxRetriesCalls = 0
    val host = SettingsWriteHost(
        retryAlert = alert,
        onError = { errors += it },
        settingsErrorText = { it.message ?: "settings failed" },
        onMaxRetriesExceeded = { maxRetriesCalls += 1 },
    )
}

class SupportCatalogLoadTest {
    private val themes = ProductDetails(
        productId = "themes.bundle",
        title = "All themes",
        description = "",
        formattedPrice = "$4.99",
    )

    @Test
    fun anEmptyCatalogAndAFailedQueryBothFailToLoad() {
        val loaded = supportCatalogLoad(ProductQueryResult.Available(listOf(themes)))
        assertEquals(mapOf("themes.bundle" to themes), loaded.products)
        assertFalse(loaded.failed)

        val empty = supportCatalogLoad(ProductQueryResult.Available(emptyList()))
        assertEquals(emptyMap(), empty.products)
        assertTrue(empty.failed)

        val unavailable = supportCatalogLoad(ProductQueryResult.Unavailable)
        assertEquals(emptyMap(), unavailable.products)
        assertTrue(unavailable.failed)
    }

    @Test
    fun aVerifiedPurchaseShowsThanksAndAnythingElseReportsStatus() {
        var thanks = 0
        var status = 0
        applySupportPurchaseFollowUp(PurchaseResult.Success("themes.bundle"), { thanks += 1 }, { status += 1 })
        assertEquals(1, thanks)
        assertEquals(0, status)
        applySupportPurchaseFollowUp(PurchaseResult.Error("tip.1", "network"), { thanks += 1 }, { status += 1 })
        assertEquals(1, thanks)
        assertEquals(1, status)
        applySupportPurchaseFollowUp(PurchaseResult.Cancelled("tip.1"), { thanks += 1 }, { status += 1 })
        assertEquals(1, thanks)
        assertEquals(2, status)
    }

    @Test
    fun aLivePurchaseListSucceedsAndAFailedQueryDoesNot() {
        var success = 0
        var unavailable = 0
        applySupportRestore(PurchaseQueryResult.Available(emptyList()), { success += 1 }, { unavailable += 1 })
        assertEquals(1, success)
        assertEquals(0, unavailable)
        applySupportRestore(PurchaseQueryResult.Unavailable, { success += 1 }, { unavailable += 1 })
        assertEquals(1, success)
        assertEquals(1, unavailable)
        applySupportRestore(null, { success += 1 }, { unavailable += 1 })
        assertEquals(1, success)
        assertEquals(1, unavailable)
    }

    @Test
    fun themeUnlockPolicyFollowsBillingFlagAndBundleEntitlement() {
        assertTrue(ownsEveryPurchasableTheme(null, billingEnabled = true))
        val store = EntitlementStore()
        assertTrue(ownsEveryPurchasableTheme(store, billingEnabled = false))
        assertFalse(ownsEveryPurchasableTheme(store, billingEnabled = true))
        store.grant(StoreCatalog.THEME_BUNDLE)
        assertTrue(ownsEveryPurchasableTheme(store, billingEnabled = true))
    }

    @Test
    fun onlyMassiveAndEpicTipsConfirmFirst() {
        assertTrue(isHighValueTip(StoreCatalog.Tip.TIP_5))
        assertTrue(isHighValueTip(StoreCatalog.Tip.TIP_6))
        listOf(
            StoreCatalog.Tip.TIP_1,
            StoreCatalog.Tip.TIP_2,
            StoreCatalog.Tip.TIP_3,
            StoreCatalog.Tip.TIP_4,
        ).forEach { assertFalse(isHighValueTip(it)) }
    }
}

class AppearanceAndLowBatteryLogicTest {
    @Test
    fun auditioningDarkOnlyLockedThemeOverridesDisplayedSchemeWithoutChangingOwnedActiveTheme() {
        val state = resolveAppearanceDisplayState(
            activeThemeId = "default",
            previewThemeId = "ember",
            storedScheme = AppColorSchemePreference.LIGHT,
            systemDark = false,
            isThemeOwned = { it == "default" },
        )
        assertEquals("ember", state.displayedTheme.id)
        assertTrue(state.isAuditioning)
        assertTrue(state.isDarkOnly)
        assertEquals(AppColorSchemePreference.DARK, state.displayedSchemePreference)
        assertTrue(state.effectiveDarkTheme)
    }

    @Test
    fun owningAuditionedThemeExitsAuditionModeAndFollowsDualModeScheme() {
        val state = resolveAppearanceDisplayState(
            activeThemeId = "spruce",
            previewThemeId = "spruce",
            storedScheme = AppColorSchemePreference.LIGHT,
            systemDark = false,
            isThemeOwned = { true },
        )
        assertEquals("spruce", state.displayedTheme.id)
        assertFalse(state.isAuditioning)
        assertFalse(state.isDarkOnly)
        assertEquals(AppColorSchemePreference.LIGHT, state.displayedSchemePreference)
        assertFalse(state.effectiveDarkTheme)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun preferencesViewModelClampsAndPersistsLowBatteryThreshold() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val prefs = StoredNotificationPreferences(InMemoryPreferencesStore()) { 0.0 }
            val vm = PreferencesSettingsViewModel(notificationPreferences = prefs)

            vm.setLowBatteryThreshold(25)
            advanceUntilIdle()
            assertEquals(25, prefs.snapshot().lowBatteryThreshold)

            vm.setLowBatteryThreshold(42)
            advanceUntilIdle()
            assertEquals(LowBatteryAlertPolicy.MAXIMUM_THRESHOLD, prefs.snapshot().lowBatteryThreshold)

            vm.setLowBatteryThreshold(1)
            advanceUntilIdle()
            assertEquals(LowBatteryAlertPolicy.CRITICAL_FLOOR, prefs.snapshot().lowBatteryThreshold)
        } finally {
            Dispatchers.resetMain()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1200dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class SettingsSlice9ComposeTest {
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
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) {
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

        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) {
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
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) {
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
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) {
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
        waitUntil(timeoutMillis = PUBLISH_WAIT_MS) {
            onAllNodesWithText(dualModeLabel).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
