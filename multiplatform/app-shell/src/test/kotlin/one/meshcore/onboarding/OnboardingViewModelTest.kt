package one.meshcore.onboarding

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OnboardingViewModelTest {
    private fun vm(prefs: InMemoryPreferencesStore = InMemoryPreferencesStore()) = OnboardingStateStore(prefs)

    @Test
    fun startsAtWelcomeRoot() {
        val model = vm()
        assertEquals(emptyList(), model.path.value)
        assertNull(model.currentStep)
    }

    @Test
    fun linearFlowVisitsEveryStepThenCompletes() = runTest {
        val model = vm()
        model.start()
        assertEquals(OnboardingStep.PERMISSIONS, model.currentStep)
        model.advance(OnboardingStep.PERMISSIONS)
        assertEquals(OnboardingStep.PAIR, model.currentStep)
        model.advance(OnboardingStep.PAIR)
        assertEquals(OnboardingStep.REGION, model.currentStep)
        model.advance(OnboardingStep.REGION)
        assertEquals(OnboardingStep.PRESET, model.currentStep)
        assertFalse(model.completed.value)
        model.advance(OnboardingStep.PRESET)
        assertTrue(model.completed.value)
    }

    @Test
    fun aRepeatedAdvanceFromTheSameStepDoesNotSkipTheNextStep() = runTest {
        val model = vm()
        model.start()
        model.advance(OnboardingStep.PERMISSIONS)
        model.advance(OnboardingStep.PAIR)
        model.advance(OnboardingStep.PAIR)
        assertEquals(
            listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.REGION),
            model.path.value,
        )
    }

    @Test
    fun aSecondResumeSeedDoesNotRewindTheUserAfterRecreation() = runTest {
        val model = vm()
        model.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR))
        model.advance(OnboardingStep.PAIR)
        model.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR))
        assertEquals(OnboardingStep.REGION, model.currentStep)
    }

    @Test
    fun resumeThatSkipsRegionGoesPairToPreset() = runTest {
        val model = vm()
        model.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.PRESET))
        assertTrue(model.regionSkipped)
        model.back()
        assertEquals(OnboardingStep.PAIR, model.currentStep)
        model.advance(OnboardingStep.PAIR)
        assertEquals(OnboardingStep.PRESET, model.currentStep)
    }

    @Test
    fun resumeWithRegionStepDoesNotSkip() {
        val model = vm()
        model.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.REGION))
        assertFalse(model.regionSkipped)
    }

    @Test
    fun backAtRootIsNoOp() {
        val model = vm()
        assertFalse(model.back())
    }

    @Test
    fun localStepTransitionsKeepPreferencesUntouched() = runTest {
        val prefs = InMemoryPreferencesStore()
        val model = vm(prefs)
        assertFalse(model.back())
        model.start()
        model.loadRegionLabelFromPrefs()
        model.seedResume(listOf(OnboardingStep.PERMISSIONS))
        model.advance(OnboardingStep.PERMISSIONS)
        assertEquals(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR), model.path.value)

        val resumed = vm(prefs)
        resumed.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.PRESET))
        resumed.back()
        assertEquals(OnboardingStep.PAIR, resumed.currentStep)
        assertTrue(prefs.snapshot().isEmpty())
        assertNull(resumed.regionLabel.value)
    }

    @Test
    fun completePersistsTheOnboardingFlag() = runTest {
        val prefs = InMemoryPreferencesStore()
        val model = vm(prefs)
        model.complete()
        assertEquals(true, prefs.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING))
        assertTrue(model.completed.value)
    }

    @Test
    fun commitRegionPersistsSelectionAndAdvancesToPreset() = runTest {
        val prefs = InMemoryPreferencesStore()
        val model = vm(prefs)
        model.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.REGION))
        model.commitRegion(RegionSelection(countryCode = "US", source = RegionSource.MANUAL))
        assertEquals(OnboardingStep.PRESET, model.currentStep)
        val stored = prefs.getString(PersistenceKeys.REGION_SELECTION)
        assertTrue(stored != null && stored.contains("US"))
        assertEquals("US", model.regionLabel.value)
    }

    @Test
    fun loadRegionLabelFromPrefsReadsCommittedSelection() = runTest {
        val prefs = InMemoryPreferencesStore()
        val writer = vm(prefs)
        writer.seedResume(listOf(OnboardingStep.REGION))
        writer.commitRegion(
            RegionSelection(
                countryCode = "DE",
                administrativeAreaCode = "BY",
                source = RegionSource.MANUAL,
            ),
        )
        val reader = vm(prefs)
        reader.loadRegionLabelFromPrefs()
        assertEquals("DE, BY", reader.regionLabel.value)
    }

    @Test
    fun aPersistFaultOnCompleteStillEntersTheShell() = runTest {
        val model = OnboardingStateStore(ThrowingPreferencesStore())
        model.complete()
        assertTrue(model.completed.value)
    }

    @Test
    fun aPersistFaultOnCommitRegionStillAdvancesToPreset() = runTest {
        val model = OnboardingStateStore(ThrowingPreferencesStore())
        model.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.REGION))
        model.commitRegion(RegionSelection(countryCode = "US", source = RegionSource.MANUAL))
        assertEquals(OnboardingStep.PRESET, model.currentStep)
        assertEquals("US", model.regionLabel.value)
    }

    @Test
    fun aCancelledCompleteLeavesOnboardingIncomplete() = runTest {
        val cancelled = CancellationException("superseded")
        val model = OnboardingStateStore(ThrowingPreferencesStore { throw cancelled })

        val thrown = assertFailsWith<CancellationException> { model.complete() }
        assertSame(cancelled, thrown)
        assertFalse(model.completed.value)
    }

    @Test
    fun aCancelledCommitRegionStaysOnRegion() = runTest {
        val cancelled = CancellationException("superseded")
        val model = OnboardingStateStore(ThrowingPreferencesStore { throw cancelled })
        model.seedResume(listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.REGION))

        val thrown = assertFailsWith<CancellationException> {
            model.commitRegion(RegionSelection(countryCode = "US", source = RegionSource.MANUAL))
        }
        assertSame(cancelled, thrown)
        assertEquals(OnboardingStep.REGION, model.currentStep)
        assertNull(model.regionLabel.value)
    }
}

private class ThrowingPreferencesStore(private val failure: () -> Nothing = { error("disk full") }) :
    PreferencesStore {
    override suspend fun getString(key: String): String? = null
    override suspend fun getBoolean(key: String): Boolean? = null
    override suspend fun getInt(key: String): Int? = null
    override suspend fun getDouble(key: String): Double? = null
    override suspend fun putString(key: String, value: String) = failure()
    override suspend fun putBoolean(key: String, value: Boolean) = failure()
    override suspend fun putInt(key: String, value: Int) = failure()
    override suspend fun putDouble(key: String, value: Double) = failure()
    override suspend fun remove(key: String) = failure()

    override suspend fun snapshot(): Map<String, Any> = emptyMap()
}
