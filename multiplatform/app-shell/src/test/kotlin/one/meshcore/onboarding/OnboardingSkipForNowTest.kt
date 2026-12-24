package one.meshcore.onboarding

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.RadioPreset
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionController
import one.meshcore.ui.PermissionUiState
import one.meshcore.uitesting.InertBleScanController
import one.meshcore.uitesting.InertConnectionActions
import one.meshcore.uitesting.TestLifecycleOwner
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class OnboardingSkipForNowTest {
    @Test
    fun skipOnTheManualRegionStepFinishesWithoutSavingAPlace() = runComposeUiTest {
        val scope = hostScope()
        val prefs = InMemoryPreferencesStore()
        val onboarding = OnboardingStateStore(prefs)
        val applies = AtomicInteger()
        try {
            showRegion(
                shell(
                    scope = scope,
                    onboarding = onboarding,
                    locationGranted = false,
                    applyRadioPreset = { applies.incrementAndGet() },
                ),
            )
            onNodeWithText(CONTINUE).assertIsDisplayed()
            onNodeWithText(SKIP_FOR_NOW).performClick()
            waitUntil { onboarding.completed.value }
            assertTrue(onboarding.completed.value)
            assertEquals(emptyList(), onboarding.path.value)
            assertEquals(0, applies.get())
            runBlocking {
                assertEquals(true, prefs.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING))
                assertNull(prefs.getString(PersistenceKeys.REGION_SELECTION))
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun skipWhileResolvingTheRegionDoesNotWaitForAPlace() = runComposeUiTest {
        val scope = hostScope()
        val prefs = InMemoryPreferencesStore()
        val onboarding = OnboardingStateStore(prefs)
        val started = CompletableDeferred<Unit>()
        try {
            showRegion(
                shell(
                    scope = scope,
                    onboarding = onboarding,
                    locationGranted = true,
                    resolveRegion = {
                        started.complete(Unit)
                        suspendCancellableCoroutine { }
                    },
                ),
            )
            waitUntil { started.isCompleted }
            onNodeWithText(FINDING_REGION, substring = true).assertIsDisplayed()
            onNodeWithText(SKIP_FOR_NOW).performClick()
            waitUntil { onboarding.completed.value }
            assertEquals(emptyList(), onboarding.path.value)
            runBlocking { assertNull(prefs.getString(PersistenceKeys.REGION_SELECTION)) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun skipOnADetectedRegionDoesNotSaveThatPlace() = runComposeUiTest {
        val scope = hostScope()
        val prefs = InMemoryPreferencesStore()
        val onboarding = OnboardingStateStore(prefs)
        val detected = RegionSelection(
            countryCode = "US",
            administrativeAreaCode = "US-CA",
            source = RegionSource.LOCATION,
        )
        try {
            showRegion(
                shell(
                    scope = scope,
                    onboarding = onboarding,
                    locationGranted = true,
                    resolveRegion = { detected },
                ),
            )
            onNodeWithText(USE_THIS_REGION).assertIsDisplayed()
            onNodeWithText(SKIP_FOR_NOW).performClick()
            waitUntil { onboarding.completed.value }
            assertEquals(emptyList(), onboarding.path.value)
            runBlocking { assertNull(prefs.getString(PersistenceKeys.REGION_SELECTION)) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun skipOnThePresetStepDoesNotWriteTheRadio() = runComposeUiTest {
        val scope = hostScope()
        val prefs = InMemoryPreferencesStore()
        val onboarding = OnboardingStateStore(prefs)
        val region = RegionSelection(countryCode = "US", source = RegionSource.MANUAL)
        val preset = onboardingSelectablePresets(region).first()
        val applies = AtomicInteger()
        try {
            showPreset(
                shell(
                    scope = scope,
                    onboarding = onboarding,
                    regionSelection = { region },
                    radioSnapshot = { CONNECTED_RADIO },
                    applyRadioPreset = { applies.incrementAndGet() },
                ),
            )
            onNodeWithText(preset.name).performClick()
            onNodeWithText(SKIP_FOR_NOW).performClick()
            waitUntil { onboarding.completed.value }
            assertEquals(0, applies.get())
            assertFalse(onboarding.path.value.contains(OnboardingStep.PRESET))
            runBlocking {
                assertEquals(true, prefs.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING))
                assertNull(prefs.getString(PersistenceKeys.REGION_SELECTION))
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun skipOnThePresetStepStaysOffWhileAPresetIsApplying() = runComposeUiTest {
        val scope = hostScope()
        val onboarding = OnboardingStateStore(InMemoryPreferencesStore())
        val region = RegionSelection(countryCode = "US", source = RegionSource.MANUAL)
        val preset = onboardingSelectablePresets(region).first()
        val applies = AtomicInteger()
        try {
            showPreset(
                shell(
                    scope = scope,
                    onboarding = onboarding,
                    regionSelection = { region },
                    radioSnapshot = { CONNECTED_RADIO },
                    applyRadioPreset = {
                        applies.incrementAndGet()
                        suspendCancellableCoroutine<Unit> { }
                    },
                ),
            )
            onNodeWithText(preset.name).performClick()
            onNodeWithText(useLabel(preset)).performClick()
            waitUntil { applies.get() == 1 }
            onNodeWithText(SKIP_FOR_NOW).assertIsNotEnabled()
            assertFalse(onboarding.completed.value)
        } finally {
            scope.cancel()
        }
    }

    private data class RegionHost(val vm: OnboardingViewModel, val uiBridge: ActivityUiHost)

    private fun androidx.compose.ui.test.ComposeUiTest.showRegion(host: RegionHost) {
        setContent {
            OnboardingSkipHost(host.uiBridge) { RegionStep(host.vm) }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.showPreset(host: RegionHost) {
        setContent {
            OnboardingSkipHost(host.uiBridge) { PresetStep(host.vm) }
        }
    }

    private fun hostScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun shell(
        @Suppress("UNUSED_PARAMETER") scope: CoroutineScope,
        onboarding: OnboardingStateStore,
        locationGranted: Boolean = false,
        resolveRegion: suspend () -> RegionSelection? = { null },
        regionSelection: () -> RegionSelection? = { null },
        radioSnapshot: () -> RadioDeviceSnapshot? = { null },
        applyRadioPreset: suspend (RadioPreset) -> Unit = {},
    ): RegionHost {
        val granted = if (locationGranted) setOf(OnboardingPermission.LOCATION) else emptySet()
        val uiBridge = object : ActivityUiHost {
            override val permissions: PermissionController = FixedPermissionController(granted)
        }
        val vm = OnboardingViewModel(
            onboarding = onboarding,
            bleScan = InertBleScanController(),
            actions = InertConnectionActions(),
            resolveRegionHandler = resolveRegion,
            regionSelectionProvider = regionSelection,
            radioSnapshotProvider = radioSnapshot,
            applyRadioPresetHandler = applyRadioPreset,
        )
        return RegionHost(vm, uiBridge)
    }

    private companion object {
        const val SKIP_FOR_NOW = "Skip for now"
        const val CONTINUE = "Continue"
        const val USE_THIS_REGION = "Use this region"
        const val FINDING_REGION = "Finding your region"
        val CONNECTED_RADIO = RadioDeviceSnapshot(
            frequencyKHz = 910_525,
            bandwidthHz = 62_500,
            spreadingFactor = 7,
            codingRate = 5,
        )

        fun useLabel(preset: RadioPreset): String = "Use ${preset.name}"
    }
}

@Composable
private fun OnboardingSkipHost(uiBridge: ActivityUiHost, content: @Composable () -> Unit) {
    val lifecycleOwner = remember { TestLifecycleOwner() }
    CompositionLocalProvider(
        LocalLifecycleOwner provides lifecycleOwner,
        LocalActivityUiHost provides uiBridge,
    ) {
        MaterialTheme { content() }
    }
}

private class FixedPermissionController(granted: Set<OnboardingPermission>) : PermissionController {
    override val state = MutableStateFlow(PermissionUiState(granted = granted, determined = granted))

    override fun request(permission: OnboardingPermission) = Unit

    override fun refresh() = Unit
}
