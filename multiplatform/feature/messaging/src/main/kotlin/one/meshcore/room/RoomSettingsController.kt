package one.meshcore.room

import one.meshcore.remotenode.BehaviorIntervalFields
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.NodeSettingsValidation
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RemoteOperationTimeoutPolicy
import one.meshcore.remotenode.SettingsApplyResult
import one.meshcore.remotenode.adoptSettingsReading
import one.meshcore.remotenode.applyBehaviorIntervalChanges
import one.meshcore.remotenode.applyIfChanged
import one.meshcore.remotenode.failureOrNull
import one.meshcore.remotenode.fetchBehaviorIntervalReadings
import one.meshcore.remotenode.parseRemoteCliResponse
import one.meshcore.remotenode.runSettingsFetchResult
import uniffi.meshcore.CliResponse
import kotlin.time.Duration

class RoomSettingsController(val helper: NodeSettingsController) {
    var guestPassword: String? = null
    var allowReadOnly: Boolean? = null
    private var originalGuestPassword: String? = null
    private var originalAllowReadOnly: Boolean? = null
    var roomAccessError: Boolean = false
        private set
    var roomAccessFailure: RemoteNodeError? = null
        private set
    val roomAccessLoaded: Boolean get() = guestPassword != null || allowReadOnly != null
    val roomAccessModified: Boolean
        get() = (guestPassword != null && guestPassword != originalGuestPassword) ||
            (allowReadOnly != null && allowReadOnly != originalAllowReadOnly)

    var advertIntervalMinutes: Int? = null
    var floodAdvertIntervalHours: Int? = null
    var floodMaxHops: Int? = null
    private var originalAdvertIntervalMinutes: Int? = null
    private var originalFloodAdvertIntervalHours: Int? = null
    private var originalFloodMaxHops: Int? = null
    var behaviorError: Boolean = false
        private set
    var behaviorFailure: RemoteNodeError? = null
        private set
    var behaviorValidation: NodeSettingsValidation.BehaviorValidation? = null
        private set
    val behaviorLoaded: Boolean
        get() = advertIntervalMinutes != null || floodAdvertIntervalHours != null || floodMaxHops != null
    val behaviorSettingsModified: Boolean
        get() = (advertIntervalMinutes != null && advertIntervalMinutes != originalAdvertIntervalMinutes) ||
            (floodAdvertIntervalHours != null && floodAdvertIntervalHours != originalFloodAdvertIntervalHours) ||
            (floodMaxHops != null && floodMaxHops != originalFloodMaxHops)

    suspend fun fetchRoomAccess() {
        roomAccessError = false
        roomAccessFailure = null
        val passwordFailure = runSettingsFetchResult {
            val response = rawReply(RoomSettingCommand.GET_GUEST_PASSWORD)
            val value = when (val parsed = parseRemoteCliResponse(response, RoomSettingCommand.GET_GUEST_PASSWORD)) {
                is CliResponse.Raw -> parsed.v1
                else -> ""
            }
            adoptSettingsReading(guestPassword, originalGuestPassword, value) { reading ->
                guestPassword = reading
                originalGuestPassword = reading
            }
        }.failureOrNull()
        val readOnlyFailure = runSettingsFetchResult {
            val response = rawReply(RoomSettingCommand.GET_ALLOW_READ_ONLY)
            (parseRemoteCliResponse(response, RoomSettingCommand.GET_ALLOW_READ_ONLY) as? CliResponse.Raw)?.let {
                val isOn = it.v1.trim().lowercase() == ON
                adoptSettingsReading(allowReadOnly, originalAllowReadOnly, isOn) { reading ->
                    allowReadOnly = reading
                    originalAllowReadOnly = reading
                }
            }
        }.failureOrNull()
        val failure = passwordFailure ?: readOnlyFailure
        roomAccessFailure = failure
        roomAccessError = failure != null
    }

    suspend fun applyRoomAccess(): SettingsApplyResult {
        val sentPassword = guestPassword
        val sentReadOnly = allowReadOnly
        return try {
            val passwordApplied = applyIfChanged(
                sentPassword,
                originalGuestPassword,
                RoomSettingCommand::setGuestPassword,
                ::commandSucceeded,
            ) {
                originalGuestPassword = it
            }
            val readOnlyApplied = applyIfChanged(
                sentReadOnly,
                originalAllowReadOnly,
                RoomSettingCommand::setAllowReadOnly,
                ::commandSucceeded,
            ) {
                originalAllowReadOnly = it
            }
            if (passwordApplied && readOnlyApplied) SettingsApplyResult.Applied else SettingsApplyResult.PartialFailure
        } catch (e: RemoteNodeError) {
            SettingsApplyResult.TransportError(e)
        }
    }

    suspend fun fetchBehaviorSettings() {
        behaviorError = false
        behaviorFailure = null
        val intervals = fetchBehaviorIntervalReadings(::contentReply)
        intervals.advertIntervalMinutes?.let {
            adoptSettingsReading(advertIntervalMinutes, originalAdvertIntervalMinutes, it) { reading ->
                advertIntervalMinutes = reading
                originalAdvertIntervalMinutes = reading
            }
        }
        intervals.floodAdvertIntervalHours?.let {
            adoptSettingsReading(floodAdvertIntervalHours, originalFloodAdvertIntervalHours, it) { reading ->
                floodAdvertIntervalHours = reading
                originalFloodAdvertIntervalHours = reading
            }
        }
        intervals.floodMaxHops?.let {
            adoptSettingsReading(floodMaxHops, originalFloodMaxHops, it) { reading ->
                floodMaxHops = reading
                originalFloodMaxHops = reading
            }
        }
        behaviorFailure = intervals.failure
        behaviorError = intervals.failure != null
    }

    suspend fun applyBehaviorSettings(): SettingsApplyResult {
        val validation =
            NodeSettingsValidation.validateBehaviorFields(advertIntervalMinutes, floodAdvertIntervalHours, floodMaxHops)
        behaviorValidation = validation
        if (validation.hasErrors) return SettingsApplyResult.InvalidFields
        val sentAdvert = advertIntervalMinutes
        val sentFloodAdvert = floodAdvertIntervalHours
        val sentFloodMax = floodMaxHops
        return try {
            val applied = applyBehaviorIntervalChanges(
                advert = sentAdvert to originalAdvertIntervalMinutes,
                floodAdvert = sentFloodAdvert to originalFloodAdvertIntervalHours,
                floodMax = sentFloodMax to originalFloodMaxHops,
                commandSucceeded = ::commandSucceeded,
                onAdvertApplied = { originalAdvertIntervalMinutes = it },
                onFloodAdvertApplied = { originalFloodAdvertIntervalHours = it },
                onFloodMaxApplied = { originalFloodMaxHops = it },
            )
            if (applied) SettingsApplyResult.Applied else SettingsApplyResult.PartialFailure
        } catch (e: RemoteNodeError) {
            SettingsApplyResult.TransportError(e)
        }
    }

    private suspend fun contentReply(command: String): CliResponse = helper.parsedReply(command, DEFAULT_TIMEOUT)

    private suspend fun commandSucceeded(command: String): Boolean = helper.commandSucceeded(command, DEFAULT_TIMEOUT)

    private suspend fun rawReply(command: String): String =
        helper.sendAndWait(command, DEFAULT_TIMEOUT, rawMatching = true)

    private companion object {
        val DEFAULT_TIMEOUT: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI
        const val ON = "on"
    }
}

fun RoomSettingsController.behaviorIntervalFields(): BehaviorIntervalFields = BehaviorIntervalFields(
    loaded = behaviorLoaded,
    sectionError = behaviorError,
    advertIntervalText = advertIntervalMinutes?.toString().orEmpty(),
    floodAdvertIntervalText = floodAdvertIntervalHours?.toString().orEmpty(),
    floodMaxHopsText = floodMaxHops?.toString().orEmpty(),
    modified = behaviorSettingsModified,
    error = behaviorFailure,
)
