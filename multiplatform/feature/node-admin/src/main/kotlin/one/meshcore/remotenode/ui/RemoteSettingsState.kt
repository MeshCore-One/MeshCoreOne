package one.meshcore.remotenode.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.remotenode.BehaviorIntervalFields
import one.meshcore.remotenode.ContactInfoSettingsFields
import one.meshcore.remotenode.IdentitySettingsFields
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.NodeSettingsValidation
import one.meshcore.remotenode.RadioSettingsFields
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RepeaterRegionEntry

data class SectionLoadState(
    val expanded: Boolean = false,
    val isLoading: Boolean = false,
    val loaded: Boolean = false,
    val hasError: Boolean = false,
    val error: RemoteNodeError? = null,
) {
    val needsLoad: Boolean get() = expanded && !loaded && !isLoading

    fun beginLoad(): SectionLoadState = copy(isLoading = true, hasError = false, error = null)

    fun finishLoad(loaded: Boolean, hasError: Boolean, error: RemoteNodeError? = null): SectionLoadState =
        copy(isLoading = false, loaded = loaded, hasError = hasError || error != null, error = error)
}

enum class RemoteMutation {
    IDENTITY,
    RADIO,
    CONTACT_INFO,
    BEHAVIOR,
    ROOM_ACCESS,
    PASSWORD,
    REBOOT,
    ADVERT,
    TIME_SYNC,
    SAVE_REGIONS,
    ADD_REGION,
    REMOVE_REGION,
    DEFAULT_SCOPE,
    REGION_FLOOD,
}

data class RemoteDeviceInfoState(
    val load: SectionLoadState = SectionLoadState(),
    val firmwareVersion: String? = null,
    val deviceTimeUtc: String? = null,
    val deviceTimeEpochSeconds: Long? = null,
    val clockDriftSeconds: Double? = null,
) {
    fun withControllerState(
        helper: NodeSettingsController,
        isLoading: Boolean = load.isLoading,
    ): RemoteDeviceInfoState = copy(
        load = SectionLoadState(
            expanded = load.expanded,
            isLoading = isLoading,
            loaded = helper.deviceInfoLoaded || helper.firmwareVersion != null,
            hasError = helper.deviceInfoError,
            error = helper.deviceInfoFailure,
        ),
        firmwareVersion = helper.firmwareVersion,
        deviceTimeUtc = helper.deviceTimeUtcString,
        deviceTimeEpochSeconds = helper.deviceTimeEpochSeconds,
        clockDriftSeconds = helper.clockDriftSeconds,
    )
}

data class RemoteIdentityState(
    val load: SectionLoadState = SectionLoadState(),
    val name: String = "",
    val latitudeText: String = "",
    val longitudeText: String = "",
    val modified: Boolean = false,
    val validation: NodeSettingsValidation.IdentityValidation? = null,
) {
    fun withSettings(fields: IdentitySettingsFields, isLoading: Boolean = load.isLoading): RemoteIdentityState = copy(
        load = load.finishLoad(
            loaded = fields.loaded,
            hasError = fields.sectionError,
            error = fields.error,
        ).copy(isLoading = isLoading),
        name = fields.name,
        latitudeText = fields.latitudeText,
        longitudeText = fields.longitudeText,
        modified = fields.modified,
    )
}

data class RemoteRadioState(
    val load: SectionLoadState = SectionLoadState(),
    val frequencyText: String = "",
    val bandwidthText: String = "",
    val spreadingFactorText: String = "",
    val codingRateText: String = "",
    val modified: Boolean = false,
) {
    fun withSettings(
        fields: RadioSettingsFields,
        isLoading: Boolean = load.isLoading,
        modified: Boolean = this.modified,
    ): RemoteRadioState = copy(
        load = load.finishLoad(
            loaded = fields.loaded,
            hasError = fields.sectionError,
            error = fields.error,
        ).copy(isLoading = isLoading),
        frequencyText = fields.frequencyText,
        bandwidthText = fields.bandwidthText,
        spreadingFactorText = fields.spreadingFactorText,
        codingRateText = fields.codingRateText,
        modified = modified,
    )
}

data class RemoteContactInfoState(
    val load: SectionLoadState = SectionLoadState(),
    val ownerInfo: String = "",
    val ownerInfoTooLong: Boolean = false,
    val modified: Boolean = false,
) {
    fun withSettings(fields: ContactInfoSettingsFields, isLoading: Boolean = load.isLoading): RemoteContactInfoState =
        copy(
            load = load.finishLoad(
                loaded = fields.loaded,
                hasError = fields.sectionError,
                error = fields.error,
            ).copy(isLoading = isLoading),
            ownerInfo = fields.ownerInfo,
            ownerInfoTooLong = fields.ownerInfoTooLong,
            modified = fields.modified,
        )
}

data class RemoteBehaviorState(
    val load: SectionLoadState = SectionLoadState(),
    val advertIntervalText: String = "",
    val floodAdvertIntervalText: String = "",
    val floodMaxHopsText: String = "",
    val modified: Boolean = false,
    val validation: NodeSettingsValidation.BehaviorValidation? = null,
) {
    fun withSettings(fields: BehaviorIntervalFields, isLoading: Boolean = load.isLoading): RemoteBehaviorState = copy(
        load = load.finishLoad(
            loaded = fields.loaded,
            hasError = fields.sectionError,
            error = fields.error,
        ).copy(isLoading = isLoading),
        advertIntervalText = fields.advertIntervalText,
        floodAdvertIntervalText = fields.floodAdvertIntervalText,
        floodMaxHopsText = fields.floodMaxHopsText,
        modified = fields.modified,
    )
}

data class RemoteSecurityState(
    val expanded: Boolean = false,
    val newPassword: String = "",
    val confirmPassword: String = "",
)

data class RemoteRegionsState(
    val load: SectionLoadState = SectionLoadState(),
    val entries: List<RepeaterRegionEntry> = emptyList(),
    val newRegionName: String = "",
    val newRegionParent: RepeaterRegionEntry.Parent = RepeaterRegionEntry.Parent.Unscoped,
    val defaultScopeName: String? = null,
    val defaultScopeLoaded: Boolean = false,
    val isLoadingDefaultScope: Boolean = false,
    val supportsRegionDefaultScope: Boolean = false,
    val hasUnsavedChanges: Boolean = false,
    val blockedDeleteRegionName: String? = null,
)

class RemoteSectionRequest(private val scope: CoroutineScope) {
    var job: Job? = null
        private set
    private var generation = 0L

    fun launch(begin: () -> Unit, onCancel: () -> Unit, onFailure: (Exception) -> Unit, read: suspend () -> Unit) {
        if (!scope.isActive) return
        val token = ++generation
        job?.cancel()
        begin()
        job = scope.launch(start = CoroutineStart.LAZY) {
            runStatusSectionRead(
                onCancel = { if (scope.isActive && generation == token) onCancel() },
                onFailure = { if (scope.isActive && generation == token) onFailure(it) },
            ) {
                currentCoroutineContext().ensureActive()
                read()
                currentCoroutineContext().ensureActive()
            }
        }
        job?.start()
    }
}

@Suppress("TooGenericExceptionCaught")
suspend fun runStatusSectionRead(onCancel: () -> Unit, onFailure: (Exception) -> Unit, read: suspend () -> Unit) {
    try {
        read()
    } catch (cancelled: CancellationException) {
        onCancel()
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        onFailure(error)
    }
}

fun <S> MutableStateFlow<S>.replaceSectionLoad(
    request: RemoteSectionRequest,
    begin: (S) -> S,
    cancelled: (S) -> S,
    onFailure: (S, Exception) -> S = { current, _ -> cancelled(current) },
    load: suspend () -> Unit,
) {
    request.launch(
        begin = { update(begin) },
        onCancel = { update(cancelled) },
        onFailure = { error -> update { current -> onFailure(current, error) } },
        read = load,
    )
}
