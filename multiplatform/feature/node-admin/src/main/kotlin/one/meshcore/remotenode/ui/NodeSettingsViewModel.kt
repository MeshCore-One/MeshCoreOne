package one.meshcore.remotenode.ui

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.model.Uuid
import one.meshcore.remotenode.ActionResult
import one.meshcore.remotenode.AdvertResult
import one.meshcore.remotenode.NodeAdminActions
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.PasswordApplyResult
import one.meshcore.remotenode.RegionOpResult
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.RepeaterRegionActions
import one.meshcore.remotenode.RepeaterRegionEntry
import one.meshcore.remotenode.RepeaterSettingsController
import one.meshcore.remotenode.SettingsApplyResult
import one.meshcore.remotenode.addChildParentFor
import one.meshcore.remotenode.behaviorIntervalFields
import one.meshcore.remotenode.contactInfoSettingsFields
import one.meshcore.remotenode.identitySettingsFields
import one.meshcore.remotenode.radioSettingsFields
import one.meshcore.remotenode.regionDeleteBlockedByChildren
import one.meshcore.remotenode.regionMutationsAllowed
import one.meshcore.settings.RadioOptions
import kotlin.time.Duration

private val NODE_SHARED_APPLY_LOCK = setOf(
    RemoteMutation.TIME_SYNC,
    RemoteMutation.RADIO,
    RemoteMutation.IDENTITY,
    RemoteMutation.CONTACT_INFO,
    RemoteMutation.PASSWORD,
    RemoteMutation.BEHAVIOR,
    RemoteMutation.DEFAULT_SCOPE,
    RemoteMutation.REGION_FLOOD,
    RemoteMutation.ADD_REGION,
    RemoteMutation.REMOVE_REGION,
    RemoteMutation.SAVE_REGIONS,
)

private val NODE_BEHAVIOR_BLOCKERS = setOf(
    RemoteMutation.TIME_SYNC,
    RemoteMutation.ADD_REGION,
    RemoteMutation.SAVE_REGIONS,
    RemoteMutation.REMOVE_REGION,
    RemoteMutation.DEFAULT_SCOPE,
    RemoteMutation.REGION_FLOOD,
)

data class NodeSettingsState(
    val routePathExpanded: Boolean = false,
    val deviceInfo: RemoteDeviceInfoState = RemoteDeviceInfoState(),
    val identity: RemoteIdentityState = RemoteIdentityState(),
    val radio: RemoteRadioState = RemoteRadioState(),
    val contactInfo: RemoteContactInfoState = RemoteContactInfoState(),
    val behavior: RemoteBehaviorState = RemoteBehaviorState(),
    val repeaterEnabled: Boolean = false,
    val isHiddenFromDiscover: Boolean = false,
    val regions: RemoteRegionsState = RemoteRegionsState(),
    val security: RemoteSecurityState = RemoteSecurityState(),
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
        (activeMutations - excluding).any { it in NODE_SHARED_APPLY_LOCK }

    fun isBehaviorBlocked(): Boolean = activeMutations.any { it in NODE_BEHAVIOR_BLOCKERS }

    internal fun withMutation(mutation: RemoteMutation, active: Boolean): NodeSettingsState = copy(
        activeMutations = if (active) activeMutations + mutation else activeMutations - mutation,
    )

    internal fun withFlash(mutation: RemoteMutation, active: Boolean): NodeSettingsState = copy(
        successFlashes = if (active) successFlashes + mutation else successFlashes - mutation,
    )
}

@Immutable
sealed interface ApplyBanner {
    data object Success : ApplyBanner

    data object RadioApplied : ApplyBanner

    data object PartialFailure : ApplyBanner
    data object InvalidFields : ApplyBanner
    data object NotLoaded : ApplyBanner

    @Immutable
    data class TransportError(val message: String, val error: RemoteNodeError? = null) : ApplyBanner
    data object RegionsSaved : ApplyBanner
    data object RegionsSaveFailed : ApplyBanner
    data object RegionUnknown : ApplyBanner
    data object RegionAddFailed : ApplyBanner
    data object RegionRemoveFailed : ApplyBanner
    data object RegionNotEmpty : ApplyBanner
    data object RegionAddValidationFailed : ApplyBanner
    data object PasswordEmpty : ApplyBanner
    data object PasswordMismatch : ApplyBanner
    data object PasswordChanged : ApplyBanner
    data object PasswordFailed : ApplyBanner
    data object RebootSent : ApplyBanner
    data object AdvertSent : ApplyBanner
    data object TimeSynced : ApplyBanner
    data object ClockAhead : ApplyBanner
    data object SyncTimeFailed : ApplyBanner

    data object NoService : ApplyBanner

    data object RadioApplyFailed : ApplyBanner

    data class FirmwareError(val message: String) : ApplyBanner

    data class UnexpectedResponse(val response: String) : ApplyBanner
}

@OptIn(kotlin.time.ExperimentalTime::class)
class NodeSettingsViewModel(
    scope: CoroutineScope,
    private val sessionId: Uuid,
    private val dependencies: Dependencies,
    nowEpochSeconds: () -> Long = { kotlin.time.Clock.System.now().epochSeconds },
) : AutoCloseable {
    private val ownerJob = SupervisorJob(scope.coroutineContext[Job])
    private val feedback = SettingsApplyFeedback(retained = !dependencies.ownsCLIHandler)
    private val scope = CoroutineScope(scope.coroutineContext + ownerJob + feedback)
    private val stateUpdates = MutableStateFlow(NodeSettingsState())
    val state: StateFlow<NodeSettingsState> = stateUpdates.asStateFlow()

    private val deviceInfoRequest = RemoteSectionRequest(this.scope)
    private val identityRequest = RemoteSectionRequest(this.scope)
    private val radioRequest = RemoteSectionRequest(this.scope)
    private val contactInfoRequest = RemoteSectionRequest(this.scope)
    private val behaviorRequest = RemoteSectionRequest(this.scope)
    private val regionsRequest = RemoteSectionRequest(this.scope)
    private val defaultScopeRequest = RemoteSectionRequest(this.scope)

    private class InFlightNodeInfo(val service: RepeaterAdminService, val deferred: Deferred<OwnerInfoResponse?>) {
        var waiters: Int = 0
    }

    private val nodeInfoMutex = Mutex()
    private var inFlightNodeInfo: InFlightNodeInfo? = null

    // Resolve the admin service per call so reconnects never send through a torn-down service
    // and edits during disconnect still update local state.
    private val controller: RepeaterSettingsController by lazy {
        val send = cliSender { service, command, timeout ->
            service.sendCommand(dependencies.sessionId() ?: sessionId, command, timeout)
        }
        val sendRaw = cliSender { service, command, timeout ->
            service.sendRawCommand(dependencies.sessionId() ?: sessionId, command, timeout)
        }
        val adminActions = NodeAdminActions(
            fetchClock = { adminOp { service, id -> service.fetchClock(id) } },
            syncClock = { adminOp { service, id -> service.syncClock(id) } },
            forceAdvert = { adminOp { service, id -> service.forceAdvert(id) } },
            changeAdminPassword = { pwd -> adminOp { service, id -> service.changeAdminPassword(id, pwd) } },
            reboot = { adminOp { service, id -> service.reboot(id) } },
        )
        val regionActions = RepeaterRegionActions(
            fetchRegions = { adminOp { service, id -> service.fetchRegions(id) } },
            fetchDefaultScope = { adminOp { service, id -> service.fetchRegionDefaultScope(id) } },
            setRegionFlood = { name, allow -> adminOp { service, id -> service.setRegionFlood(id, name, allow) } },
            setDefaultScope = { name -> adminOp { service, id -> service.setRegionDefaultScope(id, name) } },
            putRegion = { name, parent -> adminOp { service, id -> service.putRegion(id, name, parent) } },
            removeRegion = { name, clear -> adminOp { service, id -> service.removeRegion(id, name, clear) } },
            saveRegions = { adminOp { service, id -> service.saveRegions(id) } },
        )
        RepeaterSettingsController(
            helper = NodeSettingsController(send, sendRaw, adminActions, nowEpochSeconds),
            sendCommand = send,
            regionActions = regionActions,
        )
    }

    private val helper: NodeSettingsController
        get() = controller.helper

    init {
        helper.onPreFetchNodeInfo = { fetchNodeInfo() }
    }

    private suspend fun <T> adminOp(dispatch: suspend (RepeaterAdminService, Uuid) -> T): T {
        val service = requireService()
        return currentRemoteRequest({
            ownerJob.isActive &&
                dependencies.isCurrent() &&
                dependencies.repeaterAdminService() === service
        }) {
            dispatch(service, dependencies.sessionId() ?: sessionId)
        }
    }

    private fun cliSender(
        dispatch: suspend (RepeaterAdminService, String, Duration) -> String,
    ): suspend (String, Duration) -> String = { command, timeout ->
        adminOp { service, _ -> dispatch(service, command, timeout) }
    }

    private fun requireService(): RepeaterAdminService =
        dependencies.repeaterAdminService() ?: throw RemoteNodeError.NotConnected

    @Suppress("TooGenericExceptionCaught")
    suspend fun fetchNodeInfo() {
        if (stateUpdates.value.sessionEnded) return
        val service = dependencies.repeaterAdminService() ?: return
        val holder = nodeInfoMutex.withLock {
            val existing = inFlightNodeInfo?.takeIf { !it.deferred.isCompleted && it.service === service }
            if (existing != null) {
                existing.waiters += 1
                existing
            } else {
                lateinit var created: InFlightNodeInfo
                val deferred = scope.async(start = CoroutineStart.LAZY) {
                    try {
                        val response = currentRemoteRequest({
                            ownerJob.isActive &&
                                dependencies.isCurrent() &&
                                dependencies.repeaterAdminService() === service
                        }) {
                            service.requestOwnerInfo(dependencies.sessionId() ?: sessionId)
                        }
                        helper.setNodeInfo(response.firmwareVersion, response.nodeName, response.ownerInfo)
                        publishRecoveredFields()
                        response
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    } finally {
                        withContext(NonCancellable) {
                            nodeInfoMutex.withLock {
                                if (inFlightNodeInfo === created) inFlightNodeInfo = null
                            }
                        }
                    }
                }
                created = InFlightNodeInfo(service, deferred).apply { waiters = 1 }
                inFlightNodeInfo = created
                created
            }
        }
        holder.deferred.start()
        try {
            holder.deferred.await()
        } finally {
            withContext(NonCancellable) {
                nodeInfoMutex.withLock {
                    holder.waiters -= 1
                    if (holder.waiters <= 0) {
                        if (inFlightNodeInfo === holder) inFlightNodeInfo = null
                        if (!holder.deferred.isCompleted) holder.deferred.cancel()
                    }
                }
            }
        }
    }

    fun settingsShown(): Long = feedback.shown()

    fun settingsHidden(token: Long) = feedback.hidden(token)

    fun setRoutePathExpanded(expanded: Boolean) {
        stateUpdates.update { it.copy(routePathExpanded = expanded) }
    }

    private fun canMutateRegions(): Boolean {
        val current = stateUpdates.value
        if (current.sessionEnded) return false
        val load = current.regions.load
        return regionMutationsAllowed(
            regionsLoaded = load.loaded,
            isLoadingRegions = load.isLoading,
            isSavingRegions = current.isMutating(RemoteMutation.SAVE_REGIONS),
        )
    }

    private fun reportedMissingService(): Boolean {
        if (!ownerJob.isActive) return true
        if (dependencies.repeaterAdminService() != null) return false
        stateUpdates.update { it.copy(applyBanner = ApplyBanner.NoService) }
        return true
    }

    @Suppress("TooGenericExceptionCaught")
    fun confirmReboot() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        scope.launchSettingMutation(
            state = stateUpdates,
            mutation = RemoteMutation.REBOOT,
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
            execute = {
                val result = helper.reboot()
                if (result == ActionResult.Sent) {
                    val targetSessionId = dependencies.sessionId() ?: sessionId
                    withContext(NonCancellable) {
                        try {
                            dependencies.repeaterAdminService()?.disconnect(
                                targetSessionId,
                                dependencies.sessionPublicKey(),
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
                result.toSentBanner(ApplyBanner.RebootSent)
            },
        )
    }

    fun sendAdvert() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        scope.launchDeviceAction(
            state = stateUpdates,
            mutation = RemoteMutation.ADVERT,
            updates = SettingsApplyState(
                begin = { it.withMutation(RemoteMutation.ADVERT, true).copy(applyBanner = null) },
                finish = { current, banner ->
                    current.withMutation(RemoteMutation.ADVERT, false).copy(applyBanner = banner)
                },
                cancelled = { it.withMutation(RemoteMutation.ADVERT, false) },
            ),
            act = { helper.forceAdvert().toBanner() },
        )
    }

    fun syncTime() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        scope.launchDeviceAction(
            state = stateUpdates,
            mutation = RemoteMutation.TIME_SYNC,
            updates = SettingsApplyState(
                begin = { it.withMutation(RemoteMutation.TIME_SYNC, true).copy(applyBanner = null) },
                finish = { current, banner ->
                    current.withMutation(RemoteMutation.TIME_SYNC, false).copy(
                        applyBanner = banner,
                        deviceInfo = current.deviceInfo.copy(
                            deviceTimeUtc = helper.deviceTimeUtcString,
                            deviceTimeEpochSeconds = helper.deviceTimeEpochSeconds,
                            clockDriftSeconds = helper.clockDriftSeconds,
                        ),
                    )
                },
                cancelled = { it.withMutation(RemoteMutation.TIME_SYNC, false) },
            ),
            act = { helper.syncTime().toBanner() },
        )
    }

    private fun publishRecoveredFields() {
        stateUpdates.update {
            it.copy(
                identity = it.identity.withSettings(helper.identitySettingsFields()),
                radio = it.radio.withSettings(helper.radioSettingsFields()),
                contactInfo = it.contactInfo.withSettings(helper.contactInfoSettingsFields()),
                deviceInfo = it.deviceInfo.withControllerState(helper),
                regions = it.regions.copy(
                    load = it.regions.load.copy(
                        loaded = controller.regionsLoaded,
                        hasError = controller.regionsError,
                        error = controller.regionsFailure,
                    ),
                    entries = controller.regions,
                    defaultScopeName = controller.defaultScopeName,
                    defaultScopeLoaded = controller.defaultScopeLoaded,
                    isLoadingDefaultScope = controller.isLoadingDefaultScope,
                    supportsRegionDefaultScope = controller.supportsRegionDefaultScope,
                    hasUnsavedChanges = controller.hasUnsavedRegionChanges,
                ),
                behavior = it.behavior.withSettings(controller.behaviorIntervalFields()).let { b ->
                    b.copy(modified = b.load.loaded && b.modified)
                },
                repeaterEnabled = controller.repeaterEnabled == true,
                isHiddenFromDiscover = controller.isHiddenFromDiscover,
            )
        }
    }

    fun setName(value: String) {
        helper.name = value
        stateUpdates.update {
            it.copy(
                identity = it.identity.copy(
                    name = value,
                    modified = helper.identitySettingsModified,
                    validation = null,
                ),
            )
        }
    }

    fun setLatitudeText(value: String) {
        setCoordinateText(value, writeText = { copy(latitudeText = value) }) { helper.latitude = it }
    }

    fun setLongitudeText(value: String) {
        setCoordinateText(value, writeText = { copy(longitudeText = value) }) { helper.longitude = it }
    }

    fun setLocationFromPicker(latitude: Double, longitude: Double) {
        helper.latitude = latitude
        helper.longitude = longitude
        stateUpdates.update {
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

    fun setOwnerInfo(value: String) {
        helper.ownerInfo = value
        stateUpdates.update {
            it.copy(
                contactInfo = it.contactInfo.copy(
                    ownerInfo = value,
                    ownerInfoTooLong = helper.isOwnerInfoTooLong,
                    modified = helper.contactInfoSettingsModified,
                ),
            )
        }
    }

    private fun setCoordinateText(
        value: String,
        writeText: RemoteIdentityState.() -> RemoteIdentityState,
        assign: (Double?) -> Unit,
    ) {
        stateUpdates.update { it.copy(identity = it.identity.writeText().copy(validation = null)) }
        assign(value.toDoubleOrNull())
        stateUpdates.update { it.copy(identity = it.identity.copy(modified = helper.identitySettingsModified)) }
    }

    fun setFrequencyText(value: String) {
        setRadioField({ helper.frequency = value.toDoubleOrNull() }) { copy(frequencyText = value) }
    }

    fun setBandwidth(value: Double) {
        setRadioField({ helper.bandwidth = value }) { copy(bandwidthText = RadioOptions.formatBandwidthKHz(value)) }
    }

    fun setSpreadingFactor(value: Int) {
        setRadioField({ helper.spreadingFactor = value }) { copy(spreadingFactorText = value.toString()) }
    }

    fun setCodingRate(value: Int) {
        setRadioField({ helper.codingRate = value }) { copy(codingRateText = value.toString()) }
    }

    private fun setRadioField(assign: () -> Unit, write: RemoteRadioState.() -> RemoteRadioState) {
        assign()
        val modified = helper.radioSettingsModified
        stateUpdates.update { state -> state.copy(radio = state.radio.write().copy(modified = modified)) }
    }

    fun setRepeaterEnabled(value: Boolean) {
        controller.repeaterEnabled = value
        stateUpdates.update {
            it.copy(
                repeaterEnabled = value,
                behavior = it.behavior.copy(
                    modified = it.behavior.load.loaded && controller.behaviorSettingsModified,
                ),
            )
        }
    }

    fun setAdvertIntervalText(value: String) {
        setIntervalText(value, { controller.advertIntervalMinutes = it }) { copy(advertIntervalText = it) }
    }

    fun setFloodAdvertIntervalText(value: String) {
        setIntervalText(value, { controller.floodAdvertIntervalHours = it }) { copy(floodAdvertIntervalText = it) }
    }

    fun setFloodMaxHopsText(value: String) {
        setIntervalText(value, { controller.floodMaxHops = it }) { copy(floodMaxHopsText = it) }
    }

    private fun setIntervalText(
        value: String,
        assign: (Int?) -> Unit,
        write: RemoteBehaviorState.(String) -> RemoteBehaviorState,
    ) {
        assign(value.toIntOrNull())
        stateUpdates.update { state ->
            state.copy(
                behavior = state.behavior.write(value).copy(
                    modified = state.behavior.load.loaded && controller.behaviorSettingsModified,
                    validation = null,
                ),
                isHiddenFromDiscover = controller.isHiddenFromDiscover,
            )
        }
    }

    fun setNewRegionName(value: String) {
        stateUpdates.update { it.copy(regions = it.regions.copy(newRegionName = value)) }
    }

    fun setNewRegionParent(parent: RepeaterRegionEntry.Parent) {
        if (!canMutateRegions()) return
        stateUpdates.update { it.copy(regions = it.regions.copy(newRegionParent = parent)) }
    }

    fun beginAddChild(region: RepeaterRegionEntry) {
        if (!canMutateRegions()) return
        stateUpdates.update { it.copy(regions = it.regions.copy(newRegionParent = addChildParentFor(region))) }
    }

    fun setNewPassword(value: String) {
        helper.newPassword = value
        stateUpdates.update { it.copy(security = it.security.copy(newPassword = value)) }
    }

    fun setConfirmPassword(value: String) {
        helper.confirmPassword = value
        stateUpdates.update { it.copy(security = it.security.copy(confirmPassword = value)) }
    }

    fun changePassword() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        scope.launchPasswordChange(
            state = stateUpdates,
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
            change = helper::changePassword,
            flash = { current, success -> current.withFlash(RemoteMutation.PASSWORD, success) },
        )
    }

    fun loadOpenSections() {
        val state = state.value
        if (state.sessionEnded) return
        if (state.deviceInfo.load.needsLoad) loadDeviceInfo()
        if (state.identity.load.needsLoad) loadIdentity()
        if (state.radio.load.needsLoad) loadRadio()
        if (state.contactInfo.load.needsLoad) loadContactInfo()
        if (state.behavior.load.needsLoad) loadBehavior()
        if (state.regions.load.needsLoad) loadRegions()
    }

    fun loadDeviceInfo() {
        if (stateUpdates.value.sessionEnded || dependencies.repeaterAdminService() == null) return
        stateUpdates.replaceSectionLoad(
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
            stateUpdates.update {
                it.copy(
                    deviceInfo = it.deviceInfo.withControllerState(helper, isLoading = false),
                    regions = it.regions.copy(supportsRegionDefaultScope = controller.supportsRegionDefaultScope),
                )
            }
        }
    }

    fun loadIdentity() {
        if (stateUpdates.value.sessionEnded || dependencies.repeaterAdminService() == null) return
        stateUpdates.replaceSectionLoad(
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
            stateUpdates.update {
                it.copy(identity = it.identity.withSettings(helper.identitySettingsFields(), isLoading = false))
            }
        }
    }

    fun loadRadio() {
        if (stateUpdates.value.sessionEnded || dependencies.repeaterAdminService() == null) return
        stateUpdates.replaceSectionLoad(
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
            stateUpdates.update {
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

    fun loadContactInfo() {
        if (stateUpdates.value.sessionEnded || dependencies.repeaterAdminService() == null) return
        stateUpdates.replaceSectionLoad(
            request = contactInfoRequest,
            begin = { it.copy(contactInfo = it.contactInfo.copy(load = it.contactInfo.load.beginLoad())) },
            cancelled = {
                it.copy(
                    contactInfo = it.contactInfo.withSettings(helper.contactInfoSettingsFields(), isLoading = false),
                )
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
            stateUpdates.update {
                it.copy(
                    contactInfo = it.contactInfo.withSettings(helper.contactInfoSettingsFields(), isLoading = false),
                )
            }
        }
    }

    fun applyIdentity() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        scope.launchFlashedSettingsApply(
            state = stateUpdates,
            mutation = RemoteMutation.IDENTITY,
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
            apply = helper::applyIdentitySettings,
            flash = { current, success -> current.withFlash(RemoteMutation.IDENTITY, success) },
        )
    }

    fun applyRadio() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        scope.launchRadioApply(
            state = stateUpdates,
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
            apply = helper::applyRadioSettings,
        )
    }

    fun applyContactInfo() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        scope.launchFlashedSettingsApply(
            state = stateUpdates,
            mutation = RemoteMutation.CONTACT_INFO,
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
            apply = helper::applyContactInfoSettings,
            flash = { current, success -> current.withFlash(RemoteMutation.CONTACT_INFO, success) },
        )
    }

    fun loadBehavior() {
        if (stateUpdates.value.sessionEnded || dependencies.repeaterAdminService() == null) return
        stateUpdates.replaceSectionLoad(
            request = behaviorRequest,
            begin = { it.copy(behavior = it.behavior.copy(load = it.behavior.load.beginLoad())) },
            cancelled = {
                val updated = it.behavior.withSettings(controller.behaviorIntervalFields(), isLoading = false)
                it.copy(
                    behavior = updated.copy(modified = updated.load.loaded && updated.modified),
                    repeaterEnabled = controller.repeaterEnabled == true,
                    isHiddenFromDiscover = controller.isHiddenFromDiscover,
                )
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
            stateUpdates.update {
                val updated = it.behavior.withSettings(controller.behaviorIntervalFields(), isLoading = false)
                it.copy(
                    behavior = updated.copy(modified = updated.load.loaded && updated.modified),
                    repeaterEnabled = controller.repeaterEnabled == true,
                    isHiddenFromDiscover = controller.isHiddenFromDiscover,
                )
            }
        }
    }

    fun applyBehavior() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        scope.launchFlashedSettingsApply(
            state = stateUpdates,
            mutation = RemoteMutation.BEHAVIOR,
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
            apply = controller::applyBehaviorSettings,
            flash = { current, success -> current.withFlash(RemoteMutation.BEHAVIOR, success) },
        )
    }

    fun loadRegions() {
        if (stateUpdates.value.sessionEnded || dependencies.repeaterAdminService() == null) return
        stateUpdates.replaceSectionLoad(
            request = regionsRequest,
            begin = { it.copy(regions = it.regions.copy(load = it.regions.load.beginLoad())) },
            cancelled = {
                it.copy(
                    regions = it.regions.copy(
                        load = it.regions.load.copy(isLoading = false),
                        isLoadingDefaultScope = false,
                    ),
                )
            },
            onFailure = { current, failure ->
                current.copy(
                    regions = current.regions.copy(
                        load = current.regions.load.finishLoad(
                            loaded = controller.regionsLoaded,
                            hasError = true,
                            error = failure as? RemoteNodeError,
                        ),
                        isLoadingDefaultScope = false,
                    ),
                )
            },
        ) {
            if (controller.helper.firmwareVersion == null) controller.helper.onPreFetchNodeInfo?.invoke()
            controller.fetchRegions()
            if (controller.regionsLoaded && controller.supportsRegionDefaultScope) {
                controller.fetchDefaultScope()
            }
            syncRegionsState(isLoading = false)
        }
    }

    fun toggleRegionFlood(name: String) {
        runSimpleRegionMutation(RemoteMutation.REGION_FLOOD) {
            controller.toggleRegionFlood(name)
        }
    }

    fun setDefaultScope(name: String?) {
        if (stateUpdates.value.sessionEnded || reportedMissingService() || !controller.supportsRegionDefaultScope) {
            return
        }
        runSimpleRegionMutation(RemoteMutation.DEFAULT_SCOPE) {
            controller.setDefaultScope(name)
        }
    }

    fun loadDefaultScope() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        if (!controller.supportsRegionDefaultScope || !canMutateRegions()) return
        stateUpdates.replaceSectionLoad(
            request = defaultScopeRequest,
            begin = { it.copy(regions = it.regions.copy(isLoadingDefaultScope = true)) },
            cancelled = { it.copy(regions = it.regions.copy(isLoadingDefaultScope = false)) },
            onFailure = { current, failure ->
                current.copy(
                    regions = current.regions.copy(isLoadingDefaultScope = false),
                    applyBanner = (failure as? RemoteNodeError)?.toTransportBanner() ?: ApplyBanner.PartialFailure,
                )
            },
        ) {
            controller.fetchDefaultScope()
            currentCoroutineContext().ensureActive()
            syncRegionsState(isLoading = false)
        }
    }

    fun addRegion() {
        if (stateUpdates.value.sessionEnded || reportedMissingService() || !canMutateRegions()) return
        if (stateUpdates.value.isMutating(RemoteMutation.ADD_REGION)) return
        val name = stateUpdates.value.regions.newRegionName
        val parent = stateUpdates.value.regions.newRegionParent
        stateUpdates.update { it.withMutation(RemoteMutation.ADD_REGION, true).copy(applyBanner = null) }
        scope.launch {
            try {
                val result = controller.addRegion(name, parent)
                currentCoroutineContext().ensureActive()
                val clearName = result is RegionOpResult.Applied
                stateUpdates.update {
                    val keepInput = !clearName ||
                        it.regions.newRegionName != name ||
                        it.regions.newRegionParent != parent
                    it.withMutation(RemoteMutation.ADD_REGION, false).copy(
                        regions = it.regions.copy(
                            entries = controller.regions,
                            hasUnsavedChanges = controller.hasUnsavedRegionChanges,
                            newRegionName = if (keepInput) it.regions.newRegionName else "",
                            newRegionParent = if (keepInput) {
                                it.regions.newRegionParent
                            } else {
                                RepeaterRegionEntry.Parent.Unscoped
                            },
                        ),
                        applyBanner = result.toBanner(),
                    )
                }
            } finally {
                if (scope.isActive && stateUpdates.value.isMutating(RemoteMutation.ADD_REGION)) {
                    stateUpdates.update { it.withMutation(RemoteMutation.ADD_REGION, false) }
                }
            }
        }
    }

    fun removeRegion(name: String) {
        if (stateUpdates.value.sessionEnded || reportedMissingService() || !canMutateRegions()) return
        val entries = stateUpdates.value.regions.entries
        val region = entries.firstOrNull { it.name == name } ?: return
        if (region.isUnscoped) return
        if (regionDeleteBlockedByChildren(name, entries)) {
            stateUpdates.update { it.copy(regions = it.regions.copy(blockedDeleteRegionName = name)) }
            return
        }
        runSimpleRegionMutation(RemoteMutation.REMOVE_REGION) {
            controller.removeRegion(name)
        }
    }

    fun dismissBlockedDelete() {
        stateUpdates.update { it.copy(regions = it.regions.copy(blockedDeleteRegionName = null)) }
    }

    fun saveRegions() {
        if (stateUpdates.value.sessionEnded || reportedMissingService()) return
        val feedback = scope.coroutineContext[SettingsApplyFeedback]
        val token = feedback?.begin(RemoteMutation.SAVE_REGIONS)
        stateUpdates.update {
            it.withMutation(RemoteMutation.SAVE_REGIONS, true)
                .withFlash(RemoteMutation.SAVE_REGIONS, false)
                .copy(applyBanner = null)
        }
        scope.launch {
            try {
                val result = controller.saveRegions()
                currentCoroutineContext().ensureActive()
                if (token != null && !feedback.isCurrent(RemoteMutation.SAVE_REGIONS, token)) {
                    return@launch
                }
                when (result) {
                    RegionOpResult.Applied -> {
                        stateUpdates.update {
                            it.withMutation(RemoteMutation.SAVE_REGIONS, false).copy(
                                regions = it.regions.copy(hasUnsavedChanges = controller.hasUnsavedRegionChanges),
                                applyBanner = null,
                            )
                        }
                        flashApplySuccess(RemoteMutation.SAVE_REGIONS, token) { success ->
                            stateUpdates.update { it.withFlash(RemoteMutation.SAVE_REGIONS, success) }
                        }
                    }
                    RegionOpResult.SaveFailed -> finishRegionSave(ApplyBanner.RegionsSaveFailed)
                    is RegionOpResult.TransportError -> finishRegionSave(result.error.toTransportBanner())
                    else -> finishRegionSave(ApplyBanner.RegionsSaveFailed)
                }
            } catch (cancelled: CancellationException) {
                if (scope.isActive &&
                    (token == null || feedback.isCurrent(RemoteMutation.SAVE_REGIONS, token))
                ) {
                    stateUpdates.update {
                        it.withMutation(RemoteMutation.SAVE_REGIONS, false).copy(
                            regions = it.regions.copy(hasUnsavedChanges = controller.hasUnsavedRegionChanges),
                        )
                    }
                }
                throw cancelled
            }
        }
    }

    private fun runSimpleRegionMutation(mutation: RemoteMutation, action: suspend () -> RegionOpResult) {
        if (stateUpdates.value.sessionEnded || reportedMissingService() || !canMutateRegions()) return
        if (stateUpdates.value.isMutating(mutation)) return
        stateUpdates.update { it.withMutation(mutation, true).copy(applyBanner = null) }
        scope.launch {
            try {
                val result = action()
                currentCoroutineContext().ensureActive()
                syncRegionsState(applyBanner = result.toBanner())
            } catch (cancelled: CancellationException) {
                if (scope.isActive) syncRegionsState(applyBanner = null)
                throw cancelled
            } finally {
                if (scope.isActive && stateUpdates.value.isMutating(mutation)) {
                    stateUpdates.update { it.withMutation(mutation, false) }
                }
            }
        }
    }

    private fun finishRegionSave(banner: ApplyBanner) {
        stateUpdates.update {
            it.withMutation(RemoteMutation.SAVE_REGIONS, false).copy(
                regions = it.regions.copy(hasUnsavedChanges = controller.hasUnsavedRegionChanges),
                applyBanner = banner,
            )
        }
    }

    private fun syncRegionsState(isLoading: Boolean? = null, applyBanner: ApplyBanner? = null) {
        stateUpdates.update {
            it.copy(
                regions = it.regions.copy(
                    load = it.regions.load.finishLoad(
                        loaded = controller.regionsLoaded,
                        hasError = controller.regionsError,
                        error = controller.regionsFailure,
                    ).copy(isLoading = isLoading ?: it.regions.load.isLoading),
                    entries = controller.regions,
                    defaultScopeName = controller.defaultScopeName,
                    defaultScopeLoaded = controller.defaultScopeLoaded,
                    isLoadingDefaultScope = controller.isLoadingDefaultScope,
                    supportsRegionDefaultScope = controller.supportsRegionDefaultScope,
                    hasUnsavedChanges = controller.hasUnsavedRegionChanges,
                ),
                applyBanner = applyBanner ?: it.applyBanner,
            )
        }
    }

    fun setDeviceInfoExpanded(expanded: Boolean) {
        stateUpdates.update {
            it.copy(deviceInfo = it.deviceInfo.copy(load = it.deviceInfo.load.copy(expanded = expanded)))
        }
        if (stateUpdates.value.deviceInfo.load.needsLoad) loadDeviceInfo()
    }

    fun setIdentityExpanded(expanded: Boolean) {
        stateUpdates.update { it.copy(identity = it.identity.copy(load = it.identity.load.copy(expanded = expanded))) }
        if (stateUpdates.value.identity.load.needsLoad) loadIdentity()
    }

    fun setRadioExpanded(expanded: Boolean) {
        stateUpdates.update { it.copy(radio = it.radio.copy(load = it.radio.load.copy(expanded = expanded))) }
        if (stateUpdates.value.radio.load.needsLoad) loadRadio()
    }

    fun setContactInfoExpanded(expanded: Boolean) {
        stateUpdates.update {
            it.copy(contactInfo = it.contactInfo.copy(load = it.contactInfo.load.copy(expanded = expanded)))
        }
        if (stateUpdates.value.contactInfo.load.needsLoad) loadContactInfo()
    }

    fun setBehaviorExpanded(expanded: Boolean) {
        stateUpdates.update { it.copy(behavior = it.behavior.copy(load = it.behavior.load.copy(expanded = expanded))) }
        if (stateUpdates.value.behavior.load.needsLoad) loadBehavior()
    }

    fun setRegionsExpanded(expanded: Boolean) {
        stateUpdates.update { it.copy(regions = it.regions.copy(load = it.regions.load.copy(expanded = expanded))) }
        if (stateUpdates.value.regions.load.needsLoad) loadRegions()
    }

    fun setSecurityExpanded(expanded: Boolean) {
        stateUpdates.update { it.copy(security = it.security.copy(expanded = expanded)) }
    }

    fun setDeviceActionsExpanded(expanded: Boolean) {
        stateUpdates.update { it.copy(deviceActionsExpanded = expanded) }
    }

    fun setShowRebootConfirm(show: Boolean) {
        stateUpdates.update { it.copy(showRebootConfirm = show) }
    }

    fun clearApplyBanner() {
        stateUpdates.update { it.copy(applyBanner = null) }
    }

    fun cleanup() {
        if (!ownerJob.isActive) return
        ownerJob.cancel()
    }

    override fun close() {
        cleanup()
    }

    class Dependencies(
        val sessionId: () -> Uuid? = { null },
        val sessionPublicKey: () -> ByteArray = { ByteArray(0) },
        val ownsCLIHandler: Boolean = true,
        val isCurrent: () -> Boolean = { true },
        val repeaterAdminService: () -> RepeaterAdminService?,
    )
}

fun AdvertResult.toBanner(): ApplyBanner = when (this) {
    AdvertResult.Sent -> ApplyBanner.AdvertSent
    is AdvertResult.Failed -> ApplyBanner.FirmwareError(message)
    is AdvertResult.Unexpected -> ApplyBanner.UnexpectedResponse(response)
    is AdvertResult.TransportError -> error.toTransportBanner()
}

const val APPLY_SUCCESS_FLASH_MS = 1_500L

fun passwordChangeApplyEnabled(newPassword: String, confirmPassword: String, isChanging: Boolean): Boolean =
    newPassword.isNotEmpty() && newPassword == confirmPassword && !isChanging

internal suspend fun flashApplySuccess(
    mutation: RemoteMutation,
    generation: Long? = null,
    setSuccess: (Boolean) -> Unit,
) {
    val context = currentCoroutineContext()
    val feedback = context[SettingsApplyFeedback]
    val token = generation ?: feedback?.begin(mutation)
    context.ensureActive()
    setSuccess(true)
    if (feedback == null) delay(APPLY_SUCCESS_FLASH_MS) else feedback.waitUntilDisplayed()
    context.ensureActive()
    if (token == null || feedback?.isCurrent(mutation, token) == true) setSuccess(false)
}

fun <S, R> CoroutineScope.launchSettingMutation(
    state: MutableStateFlow<S>,
    mutation: RemoteMutation,
    updates: SettingsApplyState<S, R>,
    execute: suspend () -> R,
    flash: ((S, Boolean) -> S)? = null,
    shouldFlash: (R) -> Boolean = { false },
) {
    if (!isActive) return
    val feedback = coroutineContext[SettingsApplyFeedback]
    val token = feedback?.begin(mutation)
    state.update(updates.begin)
    launch {
        try {
            val result = execute()
            currentCoroutineContext().ensureActive()
            if (token != null && !feedback.isCurrent(mutation, token)) return@launch
            state.update { current -> updates.finish(current, result) }
            if (flash != null && shouldFlash(result)) {
                flashApplySuccess(mutation, token) { success -> state.update { current -> flash(current, success) } }
            }
        } catch (stopped: CancellationException) {
            if (this@launchSettingMutation.isActive && (token == null || feedback.isCurrent(mutation, token))) {
                state.update(updates.cancelled)
            }
            throw stopped
        }
    }
}

fun <S> CoroutineScope.launchFlashedSettingsApply(
    state: MutableStateFlow<S>,
    mutation: RemoteMutation,
    updates: SettingsApplyState<S, SettingsApplyResult>,
    apply: suspend () -> SettingsApplyResult,
    flash: (S, Boolean) -> S,
) = launchSettingMutation(state, mutation, updates, apply, flash) { it == SettingsApplyResult.Applied }

fun <S> CoroutineScope.launchPasswordChange(
    state: MutableStateFlow<S>,
    updates: SettingsApplyState<S, ApplyBanner?>,
    change: suspend () -> PasswordApplyResult,
    flash: (S, Boolean) -> S,
) = launchSettingMutation(state, RemoteMutation.PASSWORD, updates, { change().toBanner() }, flash) { it == null }

fun <S> CoroutineScope.launchRadioApply(
    state: MutableStateFlow<S>,
    updates: SettingsApplyState<S, SettingsApplyResult>,
    apply: suspend () -> SettingsApplyResult,
) = launchSettingMutation(state, RemoteMutation.RADIO, updates, apply)

fun <S> CoroutineScope.launchDeviceAction(
    state: MutableStateFlow<S>,
    mutation: RemoteMutation,
    updates: SettingsApplyState<S, ApplyBanner>,
    act: suspend () -> ApplyBanner,
) = launchSettingMutation(state, mutation, updates, act)
