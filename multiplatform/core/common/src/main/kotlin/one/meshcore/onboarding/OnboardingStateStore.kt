package one.meshcore.onboarding

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import one.meshcore.backup.RegionSelection
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

class OnboardingStateStore(private val prefs: PreferencesStore, private val json: Json = Json) {
    private val _path = MutableStateFlow<List<OnboardingStep>>(emptyList())

    val path: StateFlow<List<OnboardingStep>> = _path.asStateFlow()

    private val _completed = MutableStateFlow(false)

    val completed: StateFlow<Boolean> = _completed.asStateFlow()

    var regionSkipped: Boolean = false
        private set

    private var hasSeededResume = false

    val currentStep: OnboardingStep?
        get() = _path.value.lastOrNull()

    fun seedResume(steps: List<OnboardingStep>) {
        if (hasSeededResume) return
        hasSeededResume = true
        _path.value = steps
        regionSkipped = OnboardingStep.PRESET in steps && OnboardingStep.REGION !in steps
    }

    fun start() {
        if (_path.value.isEmpty()) _path.value = listOf(OnboardingStep.PERMISSIONS)
    }

    suspend fun advance(from: OnboardingStep) {
        if (currentStep != from) return
        val next = nextStep(from) ?: run {
            complete()
            return
        }
        _path.update { it + next }
    }

    fun back(): Boolean {
        if (_path.value.isEmpty()) return false
        _path.update { it.dropLast(1) }
        return true
    }

    private val _regionLabel = MutableStateFlow<String?>(null)

    val regionLabel: StateFlow<String?> = _regionLabel.asStateFlow()

    @Suppress("TooGenericExceptionCaught")
    suspend fun commitRegion(selection: RegionSelection) {
        try {
            prefs.putString(
                PersistenceKeys.REGION_SELECTION,
                json.encodeToString(RegionSelection.serializer(), selection),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
        _regionLabel.value = formatRegionLabel(selection)
        advance(OnboardingStep.REGION)
    }

    suspend fun loadRegionLabelFromPrefs() {
        val raw = prefs.getString(PersistenceKeys.REGION_SELECTION) ?: return
        runCatching {
            val selection = json.decodeFromString(RegionSelection.serializer(), raw)
            _regionLabel.value = formatRegionLabel(selection)
        }
    }

    private fun formatRegionLabel(selection: RegionSelection): String {
        val area = selection.administrativeAreaCode?.takeIf { it.isNotBlank() }
        return if (area != null) "${selection.countryCode}, $area" else selection.countryCode
    }

    suspend fun skipForNow() {
        complete()
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun complete() {
        try {
            prefs.putBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING, true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
        _completed.value = true
    }

    private fun nextStep(from: OnboardingStep): OnboardingStep? = when (from) {
        OnboardingStep.WELCOME -> OnboardingStep.PERMISSIONS
        OnboardingStep.PERMISSIONS -> OnboardingStep.PAIR
        OnboardingStep.PAIR -> if (regionSkipped) OnboardingStep.PRESET else OnboardingStep.REGION
        OnboardingStep.REGION -> OnboardingStep.PRESET
        OnboardingStep.PRESET -> null
    }
}

fun suggestedStartingPath(inputs: OnboardingResumeInputs): List<OnboardingStep> {
    if (inputs.hasCompletedOnboarding) return emptyList()
    if (inputs.pairedAccessoriesCount == 0 && inputs.lastConnectedDeviceId == null) return emptyList()

    val permissionsHandled = inputs.locationPermissionDetermined &&
        inputs.notificationPermissionDetermined &&
        inputs.bluetoothPermissionDetermined
    if (!permissionsHandled) return listOf(OnboardingStep.PERMISSIONS)

    return if (inputs.regionAlreadySet) {
        listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.PRESET)
    } else {
        listOf(OnboardingStep.PERMISSIONS, OnboardingStep.PAIR, OnboardingStep.REGION)
    }
}

data class OnboardingResumeInputs(
    val hasCompletedOnboarding: Boolean,
    val pairedAccessoriesCount: Int,
    val lastConnectedDeviceId: String?,
    val locationPermissionDetermined: Boolean,
    val notificationPermissionDetermined: Boolean,
    val bluetoothPermissionDetermined: Boolean,
    val regionAlreadySet: Boolean,
)

// Serialized names are persisted; do not change them.
@Serializable
enum class OnboardingStep {
    @SerialName("welcome")
    WELCOME,

    @SerialName("permissions")
    PERMISSIONS,

    @SerialName("pair")
    PAIR,

    @SerialName("region")
    REGION,

    @SerialName("preset")
    PRESET,
}
