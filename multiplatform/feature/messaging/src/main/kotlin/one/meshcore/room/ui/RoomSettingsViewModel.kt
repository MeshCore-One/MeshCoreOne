package one.meshcore.room.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import one.meshcore.remotenode.ActionResult
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.contactInfoSettingsFields
import one.meshcore.remotenode.identitySettingsFields
import one.meshcore.remotenode.radioSettingsFields
import one.meshcore.remotenode.ui.ApplyBanner
import one.meshcore.remotenode.ui.RemoteBehaviorState
import one.meshcore.remotenode.ui.RemoteContactInfoState
import one.meshcore.remotenode.ui.RemoteDeviceInfoState
import one.meshcore.remotenode.ui.RemoteIdentityState
import one.meshcore.remotenode.ui.RemoteMutation
import one.meshcore.remotenode.ui.RemoteRadioState
import one.meshcore.remotenode.ui.RemoteSectionRequest
import one.meshcore.remotenode.ui.RemoteSecurityState
import one.meshcore.remotenode.ui.SectionLoadState
import one.meshcore.remotenode.ui.SettingsApplyFeedback
import one.meshcore.remotenode.ui.SettingsApplyState
import one.meshcore.remotenode.ui.bannerUnlessApplied
import one.meshcore.remotenode.ui.launchDeviceAction
import one.meshcore.remotenode.ui.launchFlashedSettingsApply
import one.meshcore.remotenode.ui.launchPasswordChange
import one.meshcore.remotenode.ui.launchRadioApply
import one.meshcore.remotenode.ui.replaceSectionLoad
import one.meshcore.remotenode.ui.toBanner
import one.meshcore.remotenode.ui.toRadioBanner
import one.meshcore.remotenode.ui.toSentBanner
import one.meshcore.room.RoomAdminService
import one.meshcore.room.RoomSettingsController
import one.meshcore.room.behaviorIntervalFields
import one.meshcore.settings.RadioOptions

private val ROOM_SHARED_APPLY_LOCK = setOf(
    RemoteMutation.TIME_SYNC,
    RemoteMutation.RADIO,
    RemoteMutation.IDENTITY,
    RemoteMutation.CONTACT_INFO,
    RemoteMutation.PASSWORD,
)

data class RoomAccessState(
    val load: SectionLoadState = SectionLoadState(),
    val guestPassword: String? = null,
    val allowReadOnly: Boolean? = null,
    val modified: Boolean = false,
)

data class RoomSettingsUiState(
    val roomAccess: RoomAccessState = RoomAccessState(),
    val radio: RemoteRadioState = RemoteRadioState(),
    val behavior: RemoteBehaviorState = RemoteBehaviorState(),
    val identity: RemoteIdentityState = RemoteIdentityState(),
    val contactInfo: RemoteContactInfoState = RemoteContactInfoState(),
    val security: RemoteSecurityState = RemoteSecurityState(),
    val deviceInfo: RemoteDeviceInfoState = RemoteDeviceInfoState(),
    val deviceActionsExpanded: Boolean = false,
    val showRebootConfirm: Boolean = false,
    val sessionEnded: Boolean = false,
    val activeMutations: Set<RemoteMutation> = emptySet(),
    val successFlashes: Set<RemoteMutation> = emptySet(),
    val applyBanner: ApplyBanner? = null,
) {
    fun isMutating(mutation: RemoteMutation): Boolean = mutation in activeMutations

    fun isFlashing(mutation: RemoteMutation): Boolean = mutation in successFlashes

    fun isBlockedByOtherMutation(excluding: RemoteMutation): Boolean =
        (activeMutations - excluding).any { it in ROOM_SHARED_APPLY_LOCK }

    internal fun withMutation(mutation: RemoteMutation, active: Boolean): RoomSettingsUiState = copy(
        activeMutations = if (active) activeMutations + mutation else activeMutations - mutation,
    )

    internal fun withFlash(mutation: RemoteMutation, active: Boolean): RoomSettingsUiState = copy(
        successFlashes = if (active) successFlashes + mutation else successFlashes - mutation,
    )
}

class RoomSettingsViewModel(
    scope: CoroutineScope,
    internal val controller: RoomSettingsController,
    internal val roomAdminService: (() -> RoomAdminService?)? = null,
    private val ownsCLIHandler: Boolean = true,
    internal var onRebootDisconnect: (suspend () -> Unit)? = null,
) : AutoCloseable {
    internal val ownerJob = SupervisorJob(scope.coroutineContext[Job])
    private val feedback = SettingsApplyFeedback(retained = !ownsCLIHandler)
    val scope = CoroutineScope(scope.coroutineContext + ownerJob + feedback)
    internal val helper: NodeSettingsController get() = controller.helper

    internal val settingsState = MutableStateFlow(RoomSettingsUiState())
    val state: StateFlow<RoomSettingsUiState> = settingsState.asStateFlow()

    internal val roomAccessRequest = RemoteSectionRequest(this.scope)
    internal val roomAccessJob: Job? get() = roomAccessRequest.job
    internal val radioRequest = RemoteSectionRequest(this.scope)
    internal val radioJob: Job? get() = radioRequest.job
    internal val behaviorRequest = RemoteSectionRequest(this.scope)
    internal val behaviorJob: Job? get() = behaviorRequest.job
    internal val identityRequest = RemoteSectionRequest(this.scope)
    internal val identityJob: Job? get() = identityRequest.job
    internal val contactInfoRequest = RemoteSectionRequest(this.scope)
    internal val contactInfoJob: Job? get() = contactInfoRequest.job
    internal val deviceInfoRequest = RemoteSectionRequest(this.scope)
    internal val deviceInfoJob: Job? get() = deviceInfoRequest.job

    internal fun reportedMissingService(): Boolean {
        if (!ownerJob.isActive) return true
        val provider = roomAdminService ?: return false
        if (provider() != null) return false
        settingsState.update { it.copy(applyBanner = ApplyBanner.NoService) }
        return true
    }

    internal fun canLoad(): Boolean = !settingsState.value.sessionEnded &&
        (roomAdminService == null || roomAdminService.invoke() != null)

    fun settingsShown(): Long = feedback.shown()

    fun settingsHidden(token: Long) = feedback.hidden(token)

    fun cleanup() {
        if (!ownerJob.isActive) return
        ownerJob.cancel()
    }

    override fun close() {
        cleanup()
    }
}

fun RoomSettingsViewModel.applyRoomAccess() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchFlashedSettingsApply(
        updates = SettingsApplyState(
            begin = {
                it.withMutation(RemoteMutation.ROOM_ACCESS, true)
                    .withFlash(RemoteMutation.ROOM_ACCESS, false)
                    .copy(applyBanner = null)
            },
            finish = { current, result ->
                current.withMutation(RemoteMutation.ROOM_ACCESS, false).copy(
                    roomAccess = current.roomAccess.copy(
                        modified = current.roomAccess.load.loaded && controller.roomAccessModified,
                    ),
                    applyBanner = result.bannerUnlessApplied(),
                )
            },
            cancelled = {
                it.withMutation(RemoteMutation.ROOM_ACCESS, false).copy(
                    roomAccess = it.roomAccess.copy(
                        modified = it.roomAccess.load.loaded && controller.roomAccessModified,
                    ),
                )
            },
        ),
        mutation = RemoteMutation.ROOM_ACCESS,
        state = settingsState,
        apply = controller::applyRoomAccess,
        flash = { current, success -> current.withFlash(RemoteMutation.ROOM_ACCESS, success) },
    )
}

fun RoomSettingsViewModel.applyBehavior() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchFlashedSettingsApply(
        updates = SettingsApplyState(
            begin = {
                it.withMutation(RemoteMutation.BEHAVIOR, true)
                    .withFlash(RemoteMutation.BEHAVIOR, false)
                    .copy(applyBanner = null)
            },
            finish = { current, result ->
                current.withMutation(RemoteMutation.BEHAVIOR, false).copy(
                    behavior = current.behavior.copy(
                        modified = current.behavior.load.loaded && controller.behaviorSettingsModified,
                        validation = controller.behaviorValidation,
                    ),
                    applyBanner = result.bannerUnlessApplied(),
                )
            },
            cancelled = {
                it.withMutation(RemoteMutation.BEHAVIOR, false).copy(
                    behavior = it.behavior.copy(
                        modified = it.behavior.load.loaded && controller.behaviorSettingsModified,
                    ),
                )
            },
        ),
        mutation = RemoteMutation.BEHAVIOR,
        state = settingsState,
        apply = controller::applyBehaviorSettings,
        flash = { current, success -> current.withFlash(RemoteMutation.BEHAVIOR, success) },
    )
}

fun RoomSettingsViewModel.applyRadio() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchRadioApply(
        updates = SettingsApplyState(
            begin = { it.withMutation(RemoteMutation.RADIO, true).copy(applyBanner = null) },
            finish = { current, result ->
                current.withMutation(RemoteMutation.RADIO, false).copy(
                    radio = current.radio.copy(modified = helper.radioSettingsModified),
                    applyBanner = result.toRadioBanner(),
                )
            },
            cancelled = {
                it.withMutation(RemoteMutation.RADIO, false).copy(
                    radio = it.radio.copy(modified = helper.radioSettingsModified),
                )
            },
        ),
        state = settingsState,
        apply = helper::applyRadioSettings,
    )
}

fun RoomSettingsViewModel.applyIdentity() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchFlashedSettingsApply(
        updates = SettingsApplyState(
            begin = {
                it.withMutation(RemoteMutation.IDENTITY, true)
                    .withFlash(RemoteMutation.IDENTITY, false)
                    .copy(applyBanner = null)
            },
            finish = { current, result ->
                current.withMutation(RemoteMutation.IDENTITY, false).copy(
                    identity = current.identity.copy(
                        validation = helper.identityValidation,
                        modified = helper.identitySettingsModified,
                    ),
                    applyBanner = result.bannerUnlessApplied(),
                )
            },
            cancelled = {
                it.withMutation(RemoteMutation.IDENTITY, false).copy(
                    identity = it.identity.copy(modified = helper.identitySettingsModified),
                )
            },
        ),
        mutation = RemoteMutation.IDENTITY,
        state = settingsState,
        apply = helper::applyIdentitySettings,
        flash = { current, success -> current.withFlash(RemoteMutation.IDENTITY, success) },
    )
}

fun RoomSettingsViewModel.applyContactInfo() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchFlashedSettingsApply(
        updates = SettingsApplyState(
            begin = {
                it.withMutation(RemoteMutation.CONTACT_INFO, true)
                    .withFlash(RemoteMutation.CONTACT_INFO, false)
                    .copy(applyBanner = null)
            },
            finish = { current, result ->
                current.withMutation(RemoteMutation.CONTACT_INFO, false).copy(
                    contactInfo = current.contactInfo.copy(
                        ownerInfo = helper.ownerInfo.orEmpty(),
                        ownerInfoTooLong = helper.isOwnerInfoTooLong,
                        modified = helper.contactInfoSettingsModified,
                    ),
                    applyBanner = result.bannerUnlessApplied(),
                )
            },
            cancelled = {
                it.withMutation(RemoteMutation.CONTACT_INFO, false).copy(
                    contactInfo = it.contactInfo.copy(modified = helper.contactInfoSettingsModified),
                )
            },
        ),
        mutation = RemoteMutation.CONTACT_INFO,
        state = settingsState,
        apply = helper::applyContactInfoSettings,
        flash = { current, success -> current.withFlash(RemoteMutation.CONTACT_INFO, success) },
    )
}

fun RoomSettingsViewModel.changePassword() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchPasswordChange(
        updates = SettingsApplyState(
            begin = {
                it.withMutation(RemoteMutation.PASSWORD, true)
                    .withFlash(RemoteMutation.PASSWORD, false)
                    .copy(applyBanner = null)
            },
            finish = { current, banner ->
                current.withMutation(RemoteMutation.PASSWORD, false).copy(
                    security = current.security.copy(
                        newPassword = helper.newPassword,
                        confirmPassword = helper.confirmPassword,
                    ),
                    applyBanner = banner,
                )
            },
            cancelled = { it.withMutation(RemoteMutation.PASSWORD, false) },
        ),
        state = settingsState,
        change = helper::changePassword,
        flash = { current, success -> current.withFlash(RemoteMutation.PASSWORD, success) },
    )
}

fun RoomSettingsViewModel.setGuestPassword(value: String) {
    setRoomAccess({ controller.guestPassword = value }) { copy(guestPassword = value) }
}

fun RoomSettingsViewModel.setAllowReadOnly(value: Boolean) {
    setRoomAccess({ controller.allowReadOnly = value }) { copy(allowReadOnly = value) }
}

private fun RoomSettingsViewModel.setRoomAccess(assign: () -> Unit, write: RoomAccessState.() -> RoomAccessState) {
    assign()
    settingsState.update { state ->
        state.copy(
            roomAccess = state.roomAccess.write().copy(
                modified = state.roomAccess.load.loaded && controller.roomAccessModified,
            ),
        )
    }
}

fun RoomSettingsViewModel.setAdvertIntervalText(value: String) {
    setIntervalText(value, { controller.advertIntervalMinutes = it }) { copy(advertIntervalText = it) }
}

fun RoomSettingsViewModel.setFloodAdvertIntervalText(value: String) {
    setIntervalText(value, { controller.floodAdvertIntervalHours = it }) { copy(floodAdvertIntervalText = it) }
}

fun RoomSettingsViewModel.setFloodMaxHopsText(value: String) {
    setIntervalText(value, { controller.floodMaxHops = it }) { copy(floodMaxHopsText = it) }
}

private fun RoomSettingsViewModel.setIntervalText(
    value: String,
    assign: (Int?) -> Unit,
    write: one.meshcore.remotenode.ui.RemoteBehaviorState.(String) -> one.meshcore.remotenode.ui.RemoteBehaviorState,
) {
    assign(value.toIntOrNull())
    settingsState.update { state ->
        state.copy(
            behavior = state.behavior.write(value).copy(
                modified = state.behavior.load.loaded && controller.behaviorSettingsModified,
                validation = null,
            ),
        )
    }
}

fun RoomSettingsViewModel.setShowRebootConfirm(show: Boolean) {
    settingsState.update { it.copy(showRebootConfirm = show) }
}

fun RoomSettingsViewModel.clearApplyBanner() {
    settingsState.update { it.copy(applyBanner = null) }
}

fun RoomSettingsViewModel.sendAdvert() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchDeviceAction(
        updates = SettingsApplyState(
            begin = { it.withMutation(RemoteMutation.ADVERT, true).copy(applyBanner = null) },
            finish = { current, banner ->
                current.withMutation(RemoteMutation.ADVERT, false).copy(applyBanner = banner)
            },
            cancelled = { it.withMutation(RemoteMutation.ADVERT, false) },
        ),
        mutation = RemoteMutation.ADVERT,
        state = settingsState,
        act = { helper.forceAdvert().toBanner() },
    )
}

fun RoomSettingsViewModel.syncTime() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchDeviceAction(
        updates = SettingsApplyState(
            begin = { it.withMutation(RemoteMutation.TIME_SYNC, true).copy(applyBanner = null) },
            finish = { current, banner ->
                current.withMutation(RemoteMutation.TIME_SYNC, false).copy(
                    applyBanner = banner,
                    deviceInfo = current.deviceInfo.copy(
                        deviceTimeUtc = helper.deviceTimeUtcString,
                        clockDriftSeconds = helper.clockDriftSeconds,
                    ),
                )
            },
            cancelled = { it.withMutation(RemoteMutation.TIME_SYNC, false) },
        ),
        mutation = RemoteMutation.TIME_SYNC,
        state = settingsState,
        act = { helper.syncTime().toBanner() },
    )
}

@Suppress("TooGenericExceptionCaught")
fun RoomSettingsViewModel.confirmReboot() {
    if (settingsState.value.sessionEnded || reportedMissingService()) return
    scope.launchDeviceAction(
        updates = SettingsApplyState(
            begin = {
                it.withMutation(RemoteMutation.REBOOT, true)
                    .copy(showRebootConfirm = false, applyBanner = null)
            },
            finish = { current, banner ->
                current.withMutation(RemoteMutation.REBOOT, false).copy(
                    applyBanner = banner,
                    sessionEnded = banner == ApplyBanner.RebootSent || current.sessionEnded,
                )
            },
            cancelled = { it.withMutation(RemoteMutation.REBOOT, false) },
        ),
        mutation = RemoteMutation.REBOOT,
        state = settingsState,
        act = {
            val result = helper.reboot()
            if (result == ActionResult.Sent) {
                withContext(NonCancellable) {
                    try {
                        onRebootDisconnect?.invoke()
                    } catch (_: Exception) {
                    }
                }
            }
            result.toSentBanner(ApplyBanner.RebootSent)
        },
    )
}

fun RoomSettingsViewModel.setRoomAccessExpanded(expanded: Boolean) {
    settingsState.update {
        it.copy(roomAccess = it.roomAccess.copy(load = it.roomAccess.load.copy(expanded = expanded)))
    }
    if (settingsState.value.roomAccess.load.needsLoad) loadRoomAccess()
}

fun RoomSettingsViewModel.setRadioExpanded(expanded: Boolean) {
    settingsState.update { it.copy(radio = it.radio.copy(load = it.radio.load.copy(expanded = expanded))) }
    if (settingsState.value.radio.load.needsLoad) loadRadio()
}

fun RoomSettingsViewModel.setBehaviorExpanded(expanded: Boolean) {
    settingsState.update { it.copy(behavior = it.behavior.copy(load = it.behavior.load.copy(expanded = expanded))) }
    if (settingsState.value.behavior.load.needsLoad) loadBehavior()
}

fun RoomSettingsViewModel.setIdentityExpanded(expanded: Boolean) {
    settingsState.update { it.copy(identity = it.identity.copy(load = it.identity.load.copy(expanded = expanded))) }
    if (settingsState.value.identity.load.needsLoad) loadIdentity()
}

fun RoomSettingsViewModel.setContactInfoExpanded(expanded: Boolean) {
    settingsState.update {
        it.copy(contactInfo = it.contactInfo.copy(load = it.contactInfo.load.copy(expanded = expanded)))
    }
    if (settingsState.value.contactInfo.load.needsLoad) loadContactInfo()
}

fun RoomSettingsViewModel.setSecurityExpanded(expanded: Boolean) {
    settingsState.update { it.copy(security = it.security.copy(expanded = expanded)) }
}

fun RoomSettingsViewModel.setDeviceInfoExpanded(expanded: Boolean) {
    settingsState.update {
        it.copy(deviceInfo = it.deviceInfo.copy(load = it.deviceInfo.load.copy(expanded = expanded)))
    }
    if (settingsState.value.deviceInfo.load.needsLoad) loadDeviceInfo()
}

fun RoomSettingsViewModel.setDeviceActionsExpanded(expanded: Boolean) {
    settingsState.update { it.copy(deviceActionsExpanded = expanded) }
}

fun RoomSettingsViewModel.loadOpenSections() {
    val state = this.state.value
    if (state.roomAccess.load.needsLoad) loadRoomAccess()
    if (state.radio.load.needsLoad) loadRadio()
    if (state.behavior.load.needsLoad) loadBehavior()
    if (state.identity.load.needsLoad) loadIdentity()
    if (state.contactInfo.load.needsLoad) loadContactInfo()
    if (state.deviceInfo.load.needsLoad) loadDeviceInfo()
}

fun RoomSettingsViewModel.loadRoomAccess() {
    if (!canLoad()) return
    settingsState.replaceSectionLoad(
        request = roomAccessRequest,
        begin = { it.copy(roomAccess = it.roomAccess.copy(load = it.roomAccess.load.beginLoad())) },
        cancelled = {
            it.copy(
                roomAccess = it.roomAccess.copy(
                    load = it.roomAccess.load.copy(isLoading = false),
                    guestPassword = controller.guestPassword,
                    allowReadOnly = controller.allowReadOnly,
                    modified = controller.roomAccessModified,
                ),
            )
        },
        onFailure = { current, failure ->
            current.copy(
                roomAccess = current.roomAccess.copy(
                    load = current.roomAccess.load.finishLoad(
                        loaded = controller.roomAccessLoaded,
                        hasError = true,
                        error = failure as? RemoteNodeError,
                    ),
                    guestPassword = controller.guestPassword,
                    allowReadOnly = controller.allowReadOnly,
                    modified = controller.roomAccessModified,
                ),
            )
        },
    ) {
        controller.fetchRoomAccess()
        settingsState.update {
            it.copy(
                roomAccess = it.roomAccess.copy(
                    load = it.roomAccess.load.finishLoad(
                        loaded = controller.roomAccessLoaded,
                        hasError = controller.roomAccessError,
                        error = controller.roomAccessFailure,
                    ),
                    guestPassword = controller.guestPassword,
                    allowReadOnly = controller.allowReadOnly,
                    modified = controller.roomAccessModified,
                ),
            )
        }
    }
}

fun RoomSettingsViewModel.loadBehavior() {
    if (!canLoad()) return
    settingsState.replaceSectionLoad(
        request = behaviorRequest,
        begin = { it.copy(behavior = it.behavior.copy(load = it.behavior.load.beginLoad())) },
        cancelled = {
            it.copy(behavior = it.behavior.withSettings(controller.behaviorIntervalFields(), isLoading = false))
        },
        onFailure = { current, failure ->
            current.copy(
                behavior = current.behavior.copy(
                    load = current.behavior.load.finishLoad(
                        loaded = controller.behaviorLoaded,
                        hasError = true,
                        error = failure as? RemoteNodeError,
                    ),
                ),
            )
        },
    ) {
        controller.fetchBehaviorSettings()
        settingsState.update {
            it.copy(behavior = it.behavior.withSettings(controller.behaviorIntervalFields(), isLoading = false))
        }
    }
}

fun RoomSettingsViewModel.loadRadio() {
    if (!canLoad()) return
    settingsState.replaceSectionLoad(
        request = radioRequest,
        begin = { it.copy(radio = it.radio.copy(load = it.radio.load.beginLoad())) },
        cancelled = {
            it.copy(
                radio = it.radio.withSettings(
                    helper.radioSettingsFields(),
                    isLoading = false,
                    modified = helper.radioSettingsModified,
                ),
            )
        },
        onFailure = { current, failure ->
            current.copy(
                radio = current.radio.copy(
                    load = current.radio.load.finishLoad(
                        loaded = helper.radioLoaded,
                        hasError = true,
                        error = failure as? RemoteNodeError,
                    ),
                ),
            )
        },
    ) {
        helper.fetchRadioSettings()
        settingsState.update {
            it.copy(
                radio = it.radio.withSettings(
                    helper.radioSettingsFields(),
                    isLoading = false,
                    modified = helper.radioSettingsModified,
                ),
            )
        }
    }
}

fun RoomSettingsViewModel.loadIdentity() {
    if (!canLoad()) return
    settingsState.replaceSectionLoad(
        request = identityRequest,
        begin = { it.copy(identity = it.identity.copy(load = it.identity.load.beginLoad())) },
        cancelled = {
            it.copy(identity = it.identity.withSettings(helper.identitySettingsFields(), isLoading = false))
        },
        onFailure = { current, failure ->
            current.copy(
                identity = current.identity.copy(
                    load = current.identity.load.finishLoad(
                        loaded = helper.identityLoaded,
                        hasError = true,
                        error = failure as? RemoteNodeError,
                    ),
                ),
            )
        },
    ) {
        helper.fetchIdentity()
        settingsState.update {
            it.copy(identity = it.identity.withSettings(helper.identitySettingsFields(), isLoading = false))
        }
    }
}

fun RoomSettingsViewModel.loadContactInfo() {
    if (!canLoad()) return
    settingsState.replaceSectionLoad(
        request = contactInfoRequest,
        begin = { it.copy(contactInfo = it.contactInfo.copy(load = it.contactInfo.load.beginLoad())) },
        cancelled = {
            it.copy(contactInfo = it.contactInfo.withSettings(helper.contactInfoSettingsFields(), isLoading = false))
        },
        onFailure = { current, failure ->
            current.copy(
                contactInfo = current.contactInfo.copy(
                    load = current.contactInfo.load.finishLoad(
                        loaded = helper.contactInfoLoaded,
                        hasError = true,
                        error = failure as? RemoteNodeError,
                    ),
                ),
            )
        },
    ) {
        helper.fetchContactInfo()
        settingsState.update {
            it.copy(contactInfo = it.contactInfo.withSettings(helper.contactInfoSettingsFields(), isLoading = false))
        }
    }
}

fun RoomSettingsViewModel.loadDeviceInfo() {
    if (!canLoad()) return
    settingsState.replaceSectionLoad(
        request = deviceInfoRequest,
        begin = { it.copy(deviceInfo = it.deviceInfo.copy(load = it.deviceInfo.load.beginLoad())) },
        cancelled = {
            it.copy(
                deviceInfo = it.deviceInfo.copy(
                    load = it.deviceInfo.load.copy(isLoading = false),
                    firmwareVersion = helper.firmwareVersion,
                ),
            )
        },
        onFailure = { current, failure ->
            current.copy(
                deviceInfo = current.deviceInfo.copy(
                    load = current.deviceInfo.load.finishLoad(
                        loaded = helper.deviceInfoLoaded || helper.firmwareVersion != null,
                        hasError = true,
                        error = failure as? RemoteNodeError,
                    ),
                ),
            )
        },
    ) {
        helper.fetchDeviceInfo()
        settingsState.update {
            it.copy(deviceInfo = it.deviceInfo.withControllerState(helper, isLoading = false))
        }
    }
}

fun RoomSettingsViewModel.setFrequencyText(value: String) {
    setRadioField({ helper.frequency = value.toDoubleOrNull() }) { copy(frequencyText = value) }
}

fun RoomSettingsViewModel.setBandwidth(value: Double) {
    setRadioField({ helper.bandwidth = value }) { copy(bandwidthText = RadioOptions.formatBandwidthKHz(value)) }
}

fun RoomSettingsViewModel.setSpreadingFactor(value: Int) {
    setRadioField({ helper.spreadingFactor = value }) { copy(spreadingFactorText = value.toString()) }
}

fun RoomSettingsViewModel.setCodingRate(value: Int) {
    setRadioField({ helper.codingRate = value }) { copy(codingRateText = value.toString()) }
}

private fun RoomSettingsViewModel.setRadioField(assign: () -> Unit, write: RemoteRadioState.() -> RemoteRadioState) {
    assign()
    val modified = helper.radioSettingsModified
    settingsState.update { state -> state.copy(radio = state.radio.write().copy(modified = modified)) }
}

fun RoomSettingsViewModel.setName(value: String) {
    helper.name = value
    settingsState.update {
        it.copy(
            identity = it.identity.copy(
                name = value,
                modified = helper.identitySettingsModified,
                validation = null,
            ),
        )
    }
}

fun RoomSettingsViewModel.setLatitudeText(value: String) {
    setCoordinateText(value, assign = { helper.latitude = it }) { text, modified ->
        copy(latitudeText = text, validation = null, modified = modified)
    }
}

fun RoomSettingsViewModel.setLongitudeText(value: String) {
    setCoordinateText(value, assign = { helper.longitude = it }) { text, modified ->
        copy(longitudeText = text, validation = null, modified = modified)
    }
}

private fun RoomSettingsViewModel.setCoordinateText(
    value: String,
    assign: (Double?) -> Unit,
    write: RemoteIdentityState.(String, Boolean) -> RemoteIdentityState,
) {
    assign(value.toDoubleOrNull())
    val modified = helper.identitySettingsModified
    settingsState.update { it.copy(identity = it.identity.write(value, modified)) }
}

fun RoomSettingsViewModel.setLocationFromPicker(latitude: Double, longitude: Double) {
    helper.latitude = latitude
    helper.longitude = longitude
    settingsState.update {
        it.copy(
            identity = it.identity.copy(
                latitudeText = latitude.toString(),
                longitudeText = longitude.toString(),
                modified = helper.identitySettingsModified,
                validation = null,
            ),
        )
    }
}

fun RoomSettingsViewModel.setOwnerInfo(value: String) {
    helper.ownerInfo = value
    settingsState.update {
        it.copy(
            contactInfo = it.contactInfo.copy(
                ownerInfo = value,
                ownerInfoTooLong = helper.isOwnerInfoTooLong,
                modified = helper.contactInfoSettingsModified,
            ),
        )
    }
}

fun RoomSettingsViewModel.setNewPassword(value: String) {
    helper.newPassword = value
    settingsState.update { it.copy(security = it.security.copy(newPassword = value)) }
}

fun RoomSettingsViewModel.setConfirmPassword(value: String) {
    helper.confirmPassword = value
    settingsState.update { it.copy(security = it.security.copy(confirmPassword = value)) }
}
