package one.meshcore.remotenode

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.settings.RadioOptions
import uniffi.mc1_ffi.remoteNodeSettingsLimits
import uniffi.mc1_ffi.validateRemoteBehaviorFields
import uniffi.mc1_ffi.validateRemoteIdentityFields
import uniffi.meshcore.CliResponse
import kotlin.time.Duration

sealed interface SettingsApplyResult {
    data object Applied : SettingsApplyResult

    data object PartialFailure : SettingsApplyResult

    data object InvalidFields : SettingsApplyResult

    data object NotLoaded : SettingsApplyResult
    data class TransportError(val error: RemoteNodeError) : SettingsApplyResult
}

sealed interface PasswordApplyResult {
    data object Applied : PasswordApplyResult
    data object Empty : PasswordApplyResult
    data object Mismatch : PasswordApplyResult
    data object Failed : PasswordApplyResult
    data class TransportError(val error: RemoteNodeError) : PasswordApplyResult
}

sealed interface ActionResult {
    data object Sent : ActionResult
    data class TransportError(val error: RemoteNodeError) : ActionResult
}

sealed interface AdvertResult {
    data object Sent : AdvertResult
    data class Failed(val message: String) : AdvertResult
    data class Unexpected(val response: String) : AdvertResult
    data class TransportError(val error: RemoteNodeError) : AdvertResult
}

sealed interface SettingsFetchResult {
    data object Loaded : SettingsFetchResult
    data class Failed(val error: RemoteNodeError) : SettingsFetchResult
}

sealed interface SyncTimeResult {
    data object Synced : SyncTimeResult
    data object ClockAhead : SyncTimeResult
    data class Failed(val message: String) : SyncTimeResult
    data class Unexpected(val response: String) : SyncTimeResult
    data class TransportError(val error: RemoteNodeError) : SyncTimeResult
}

class NodeAdminActions(
    val fetchClock: suspend () -> RemoteClockReading,
    val syncClock: suspend () -> RemoteClockSyncOutcome,
    val forceAdvert: suspend () -> RemoteAdvertOutcome,
    val changeAdminPassword: suspend (newPassword: String) -> Unit,
    val reboot: suspend () -> Unit,
)

data class NodeSettingsSnapshot(
    val firmwareVersion: String? = null,
    val deviceTimeUtc: String? = null,
    val deviceTimeEpochSeconds: Long? = null,
    val deviceInfoError: Boolean = false,
    val deviceInfoFailure: RemoteNodeError? = null,
    val clockDriftSeconds: Double? = null,
    val name: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val originalName: String? = null,
    val originalLatitude: Double? = null,
    val originalLongitude: Double? = null,
    val identityError: Boolean = false,
    val identityFailure: RemoteNodeError? = null,
    val identityValidation: NodeSettingsValidation.IdentityValidation? = null,
    val frequency: Double? = null,
    val bandwidth: Double? = null,
    val spreadingFactor: Int? = null,
    val codingRate: Int? = null,
    val originalFrequency: Double? = null,
    val originalBandwidth: Double? = null,
    val originalSpreadingFactor: Int? = null,
    val originalCodingRate: Int? = null,
    val radioError: Boolean = false,
    val radioFailure: RemoteNodeError? = null,
    val ownerInfo: String? = null,
    val originalOwnerInfo: String? = null,
    val contactInfoError: Boolean = false,
    val contactInfoFailure: RemoteNodeError? = null,
    val newPassword: String = "",
    val confirmPassword: String = "",
)

@OptIn(kotlin.time.ExperimentalTime::class)
class NodeSettingsController(
    private val sendCommand: suspend (command: String, timeout: Duration) -> String,
    private val sendRawCommand: suspend (command: String, timeout: Duration) -> String,
    private val adminActions: NodeAdminActions,
    private val nowEpochSeconds: () -> Long = { kotlin.time.Clock.System.now().epochSeconds },
) {
    private val mutableSnapshot = MutableStateFlow(NodeSettingsSnapshot())
    val snapshot: StateFlow<NodeSettingsSnapshot> = mutableSnapshot.asStateFlow()

    var onPreFetchNodeInfo: (suspend () -> Unit)? = null

    var firmwareVersion: String?
        get() = mutableSnapshot.value.firmwareVersion
        internal set(value) = mutableSnapshot.update { it.copy(firmwareVersion = value) }
    val deviceInfoError: Boolean get() = mutableSnapshot.value.deviceInfoError
    val deviceInfoFailure: RemoteNodeError? get() = mutableSnapshot.value.deviceInfoFailure
    val deviceInfoLoaded: Boolean get() = mutableSnapshot.value.deviceTimeUtc != null
    val deviceTimeUtcString: String? get() = mutableSnapshot.value.deviceTimeUtc
    val deviceTimeEpochSeconds: Long? get() = mutableSnapshot.value.deviceTimeEpochSeconds
    val clockDriftSeconds: Double? get() = mutableSnapshot.value.clockDriftSeconds

    var name: String?
        get() = mutableSnapshot.value.name
        set(value) = mutableSnapshot.update { it.copy(name = value) }
    var latitude: Double?
        get() = mutableSnapshot.value.latitude
        set(value) = mutableSnapshot.update { it.copy(latitude = value) }
    var longitude: Double?
        get() = mutableSnapshot.value.longitude
        set(value) = mutableSnapshot.update { it.copy(longitude = value) }
    val originalName: String? get() = mutableSnapshot.value.originalName
    val originalLatitude: Double? get() = mutableSnapshot.value.originalLatitude
    val originalLongitude: Double? get() = mutableSnapshot.value.originalLongitude
    val identityError: Boolean get() = mutableSnapshot.value.identityError
    val identityFailure: RemoteNodeError? get() = mutableSnapshot.value.identityFailure
    val identityValidation: NodeSettingsValidation.IdentityValidation?
        get() = mutableSnapshot.value.identityValidation
    val identityLoaded: Boolean
        get() = with(mutableSnapshot.value) {
            originalName != null || originalLatitude != null || originalLongitude != null
        }
    val identitySettingsModified: Boolean
        get() = identityLoaded &&
            with(mutableSnapshot.value) {
                (name != null && name != originalName) ||
                    (latitude != null && latitude != originalLatitude) ||
                    (longitude != null && longitude != originalLongitude)
            }

    var frequency: Double?
        get() = mutableSnapshot.value.frequency
        set(value) = mutableSnapshot.update { it.copy(frequency = value) }
    var bandwidth: Double?
        get() = mutableSnapshot.value.bandwidth
        set(value) = mutableSnapshot.update { it.copy(bandwidth = value) }
    var spreadingFactor: Int?
        get() = mutableSnapshot.value.spreadingFactor
        set(value) = mutableSnapshot.update { it.copy(spreadingFactor = value) }
    var codingRate: Int?
        get() = mutableSnapshot.value.codingRate
        set(value) = mutableSnapshot.update { it.copy(codingRate = value) }
    val radioError: Boolean get() = mutableSnapshot.value.radioError
    val radioFailure: RemoteNodeError? get() = mutableSnapshot.value.radioFailure
    val radioSettingsModified: Boolean
        get() = radioLoaded &&
            with(mutableSnapshot.value) {
                (frequency != null && frequency != originalFrequency) ||
                    (bandwidth != null && bandwidth != originalBandwidth) ||
                    (spreadingFactor != null && spreadingFactor != originalSpreadingFactor) ||
                    (codingRate != null && codingRate != originalCodingRate)
            }
    val radioLoaded: Boolean
        get() = with(mutableSnapshot.value) {
            originalFrequency != null ||
                originalBandwidth != null ||
                originalSpreadingFactor != null ||
                originalCodingRate != null
        }

    var ownerInfo: String?
        get() = mutableSnapshot.value.ownerInfo
        set(value) = mutableSnapshot.update { it.copy(ownerInfo = value) }
    val originalOwnerInfo: String? get() = mutableSnapshot.value.originalOwnerInfo
    val contactInfoError: Boolean get() = mutableSnapshot.value.contactInfoError
    val contactInfoFailure: RemoteNodeError? get() = mutableSnapshot.value.contactInfoFailure
    val contactInfoLoaded: Boolean get() = mutableSnapshot.value.originalOwnerInfo != null
    val contactInfoSettingsModified: Boolean
        get() = contactInfoLoaded && with(mutableSnapshot.value) { ownerInfo != originalOwnerInfo }
    val ownerInfoCharCount: Int get() = ownerInfoCharacterCount(mutableSnapshot.value.ownerInfo ?: "")
    val isOwnerInfoTooLong: Boolean
        get() = ownerInfoCharCount > NodeSettingsValidation.OWNER_INFO_MAX_LENGTH

    var newPassword: String
        get() = mutableSnapshot.value.newPassword
        set(value) = mutableSnapshot.update { it.copy(newPassword = value) }
    var confirmPassword: String
        get() = mutableSnapshot.value.confirmPassword
        set(value) = mutableSnapshot.update { it.copy(confirmPassword = value) }

    suspend fun sendAndWait(
        command: String,
        timeout: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI,
        rawMatching: Boolean = false,
    ): String = checkedSettingsCommand {
        if (rawMatching) sendRawCommand(command, timeout) else sendCommand(command, timeout)
    }

    suspend fun parsedReply(
        command: String,
        timeout: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI,
    ): CliResponse = parseRemoteCliResponse(sendAndWait(command, timeout), command)

    suspend fun commandSucceeded(
        command: String,
        timeout: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI,
    ): Boolean = remoteCliCommandSucceeded { sendAndWait(command, timeout) }

    fun setNodeInfo(firmwareVersion: String?, name: String?, ownerInfo: String?) {
        mutableSnapshot.update { current ->
            var next = current
            firmwareVersion?.let { next = next.copy(firmwareVersion = it) }
            name?.let { reading ->
                if (next.name == next.originalName) {
                    next = next.copy(name = reading, originalName = reading)
                }
            }
            ownerInfo?.let { wire ->
                val display = OwnerInfoFormat.display(wire)
                next = next.copy(contactInfoError = false, contactInfoFailure = null)
                if (next.ownerInfo == next.originalOwnerInfo) {
                    next = next.copy(ownerInfo = display, originalOwnerInfo = display)
                }
            }
            next
        }
    }

    fun applyClockReading(reading: RemoteClockReading) {
        val drift = (reading.utcEpochSeconds - nowEpochSeconds()).toDouble()
        mutableSnapshot.update {
            it.copy(
                deviceTimeUtc = reading.formattedUtc,
                deviceTimeEpochSeconds = reading.utcEpochSeconds,
                clockDriftSeconds = drift,
            )
        }
    }

    suspend fun fetchDeviceInfo() {
        mutableSnapshot.update { it.copy(deviceInfoError = false, deviceInfoFailure = null) }
        if (firmwareVersion == null) onPreFetchNodeInfo?.invoke()
        val versionFailure = if (firmwareVersion == null) {
            runSettingsFetchResult {
                val reply = parsedReply("ver")
                (reply as? CliResponse.Version)?.let { firmwareVersion = it.v1 }
            }.failureOrNull()
        } else {
            null
        }
        val clockFailure = runSettingsFetchResult {
            applyClockReading(adminActions.fetchClock())
        }.failureOrNull()
        val failure = versionFailure ?: clockFailure
        mutableSnapshot.update { it.copy(deviceInfoFailure = failure, deviceInfoError = failure != null) }
    }

    suspend fun syncTime(): SyncTimeResult = try {
        when (val outcome = adminActions.syncClock()) {
            is RemoteClockSyncOutcome.Synced -> {
                val clock = outcome.clock
                if (clock != null) {
                    applyClockReading(clock)
                } else {
                    mutableSnapshot.update { it.copy(clockDriftSeconds = null) }
                }
                SyncTimeResult.Synced
            }
            RemoteClockSyncOutcome.ClockAhead -> SyncTimeResult.ClockAhead
            is RemoteClockSyncOutcome.Failed -> SyncTimeResult.Failed(outcome.message)
            is RemoteClockSyncOutcome.Unexpected -> SyncTimeResult.Unexpected(outcome.response)
        }
    } catch (e: RemoteNodeError) {
        SyncTimeResult.TransportError(e)
    }

    suspend fun fetchIdentity() {
        mutableSnapshot.update { it.copy(identityError = false, identityFailure = null) }
        if (originalName == null) onPreFetchNodeInfo?.invoke()
        val nameFailure = if (originalName == null) {
            runSettingsFetchResult {
                (parsedReply("get name") as? CliResponse.Name)?.let { reply ->
                    mutableSnapshot.update { current ->
                        if (current.name == current.originalName) {
                            current.copy(name = reply.v1, originalName = reply.v1)
                        } else {
                            current
                        }
                    }
                }
            }.failureOrNull()
        } else {
            null
        }
        val latitudeFailure = runSettingsFetchResult {
            (parsedReply("get lat") as? CliResponse.Latitude)?.let { reply ->
                mutableSnapshot.update { current ->
                    if (current.latitude == current.originalLatitude) {
                        current.copy(latitude = reply.v1, originalLatitude = reply.v1)
                    } else {
                        current
                    }
                }
            }
        }.failureOrNull()
        val longitudeFailure = runSettingsFetchResult {
            (parsedReply("get lon") as? CliResponse.Longitude)?.let { reply ->
                mutableSnapshot.update { current ->
                    if (current.longitude == current.originalLongitude) {
                        current.copy(longitude = reply.v1, originalLongitude = reply.v1)
                    } else {
                        current
                    }
                }
            }
        }.failureOrNull()
        val failure = nameFailure ?: latitudeFailure ?: longitudeFailure
        mutableSnapshot.update { it.copy(identityFailure = failure, identityError = failure != null) }
    }

    suspend fun applyIdentitySettings(): SettingsApplyResult {
        val current = mutableSnapshot.value
        val validation = NodeSettingsValidation.validateIdentityFields(
            current.name,
            current.latitude,
            current.longitude,
        )
        mutableSnapshot.update { it.copy(identityValidation = validation) }
        if (validation.hasErrors) return SettingsApplyResult.InvalidFields
        val currentName = current.name
        val currentLat = current.latitude
        val currentLon = current.longitude
        return try {
            var allOk = true
            if (currentName != null && currentName != current.originalName) {
                if (commandSucceeded("set name $currentName")) {
                    mutableSnapshot.update { it.copy(originalName = currentName) }
                } else {
                    allOk = false
                }
            }
            if (currentLat != null && currentLat != current.originalLatitude) {
                if (commandSucceeded("set lat $currentLat")) {
                    mutableSnapshot.update { it.copy(originalLatitude = currentLat) }
                } else {
                    allOk = false
                }
            }
            if (currentLon != null && currentLon != current.originalLongitude) {
                if (commandSucceeded("set lon $currentLon")) {
                    mutableSnapshot.update { it.copy(originalLongitude = currentLon) }
                } else {
                    allOk = false
                }
            }
            if (allOk) SettingsApplyResult.Applied else SettingsApplyResult.PartialFailure
        } catch (e: RemoteNodeError) {
            SettingsApplyResult.TransportError(e)
        }
    }

    suspend fun fetchRadioSettings() {
        mutableSnapshot.update { it.copy(radioError = false, radioFailure = null) }
        val failure = runSettingsFetchResult {
            (parsedReply("get radio") as? CliResponse.Radio)?.let(::adoptRadio)
        }.failureOrNull()
        mutableSnapshot.update { it.copy(radioFailure = failure, radioError = failure != null) }
    }

    private fun adoptRadio(radio: CliResponse.Radio) {
        val snappedBandwidth = RadioOptions.nearestBandwidthKHz(radio.bandwidth)
        mutableSnapshot.update { current ->
            var next = current
            if (next.frequency == next.originalFrequency) {
                next = next.copy(frequency = radio.frequency, originalFrequency = radio.frequency)
            }
            if (next.bandwidth == next.originalBandwidth) {
                next = next.copy(bandwidth = snappedBandwidth, originalBandwidth = snappedBandwidth)
            }
            if (next.spreadingFactor == next.originalSpreadingFactor) {
                next = next.copy(
                    spreadingFactor = radio.spreadingFactor,
                    originalSpreadingFactor = radio.spreadingFactor,
                )
            }
            if (next.codingRate == next.originalCodingRate) {
                next = next.copy(codingRate = radio.codingRate, originalCodingRate = radio.codingRate)
            }
            next
        }
    }

    suspend fun applyRadioSettings(): SettingsApplyResult {
        val current = mutableSnapshot.value
        val freq = current.frequency
        val bw = current.bandwidth
        val sf = current.spreadingFactor
        val cr = current.codingRate
        return when {
            freq == null || bw == null || sf == null || cr == null -> SettingsApplyResult.NotLoaded
            else -> try {
                if (commandSucceeded("set radio $freq,$bw,$sf,$cr")) {
                    mutableSnapshot.update {
                        it.copy(
                            originalFrequency = freq,
                            originalBandwidth = bw,
                            originalSpreadingFactor = sf,
                            originalCodingRate = cr,
                        )
                    }
                    SettingsApplyResult.Applied
                } else {
                    SettingsApplyResult.PartialFailure
                }
            } catch (e: RemoteNodeError) {
                SettingsApplyResult.TransportError(e)
            }
        }
    }

    suspend fun fetchContactInfo() {
        val hadOriginal = mutableSnapshot.value.originalOwnerInfo != null
        mutableSnapshot.update { it.copy(contactInfoError = false, contactInfoFailure = null) }
        if (!hadOriginal) onPreFetchNodeInfo?.invoke()
        if (!hadOriginal && mutableSnapshot.value.originalOwnerInfo != null) return
        val failure = runSettingsFetchResult {
            (parsedReply("get owner.info") as? CliResponse.OwnerInfo)
                ?.let { reply ->
                    val display = OwnerInfoFormat.display(reply.v1)
                    mutableSnapshot.update { current ->
                        if (current.ownerInfo == current.originalOwnerInfo) {
                            current.copy(ownerInfo = display, originalOwnerInfo = display)
                        } else {
                            current
                        }
                    }
                }
        }.failureOrNull()
        mutableSnapshot.update { it.copy(contactInfoFailure = failure, contactInfoError = failure != null) }
    }

    suspend fun applyContactInfoSettings(): SettingsApplyResult {
        if (isOwnerInfoTooLong) return SettingsApplyResult.InvalidFields
        return try {
            val sent = mutableSnapshot.value.ownerInfo ?: ""
            val normalized = OwnerInfoFormat.display(sent)
            val wire = OwnerInfoFormat.wire(normalized)
            if (commandSucceeded("set owner.info $wire")) {
                mutableSnapshot.update { current ->
                    current.copy(
                        ownerInfo = if (current.ownerInfo == sent) normalized else current.ownerInfo,
                        originalOwnerInfo = normalized,
                    )
                }
                SettingsApplyResult.Applied
            } else {
                SettingsApplyResult.PartialFailure
            }
        } catch (e: RemoteNodeError) {
            SettingsApplyResult.TransportError(e)
        }
    }

    suspend fun changePassword(): PasswordApplyResult {
        val current = mutableSnapshot.value
        if (current.newPassword.isEmpty()) return PasswordApplyResult.Empty
        if (current.newPassword != current.confirmPassword) return PasswordApplyResult.Mismatch
        val sent = current.newPassword
        return try {
            adminActions.changeAdminPassword(sent)
            mutableSnapshot.update { latest ->
                if (latest.newPassword == sent && latest.confirmPassword == sent) {
                    latest.copy(newPassword = "", confirmPassword = "")
                } else {
                    latest
                }
            }
            PasswordApplyResult.Applied
        } catch (_: RemoteNodeError.RadioCliRejected) {
            PasswordApplyResult.Failed
        } catch (_: RemoteNodeError.InvalidResponse) {
            PasswordApplyResult.Failed
        } catch (e: RemoteNodeError) {
            PasswordApplyResult.TransportError(e)
        }
    }

    suspend fun reboot(): ActionResult = try {
        adminActions.reboot()
        ActionResult.Sent
    } catch (_: RemoteNodeError.Timeout) {
        ActionResult.Sent
    } catch (e: RemoteNodeError) {
        ActionResult.TransportError(e)
    }

    suspend fun forceAdvert(): AdvertResult = try {
        when (val outcome = adminActions.forceAdvert()) {
            RemoteAdvertOutcome.Sent -> AdvertResult.Sent
            is RemoteAdvertOutcome.Failed -> AdvertResult.Failed(outcome.message)
            is RemoteAdvertOutcome.Unexpected -> AdvertResult.Unexpected(outcome.response)
        }
    } catch (e: RemoteNodeError) {
        AdvertResult.TransportError(e)
    }
}

fun ownerInfoCharacterCount(text: String): Int = OwnerInfoFormat.wire(text).encodeToByteArray().size

fun SettingsFetchResult.failureOrNull(): RemoteNodeError? = (this as? SettingsFetchResult.Failed)?.error

suspend inline fun runSettingsFetchResult(block: () -> Unit): SettingsFetchResult = try {
    block()
    SettingsFetchResult.Loaded
} catch (error: RemoteNodeError) {
    SettingsFetchResult.Failed(error)
}

suspend inline fun runSettingsFetch(block: () -> Unit): Boolean =
    runSettingsFetchResult(block) is SettingsFetchResult.Failed

inline fun <T> adoptSettingsReading(current: T?, original: T?, reading: T, adopt: (T) -> Unit) {
    if (current == original) adopt(reading)
}

object NodeSettingsValidation {
    private val limits by lazy { remoteNodeSettingsLimits() }

    val OWNER_INFO_MAX_LENGTH: Int get() = limits.ownerInfoMaxLength.toInt()

    val ADVERT_INTERVAL_MINUTES_RANGE: IntRange
        get() = limits.advertIntervalMinMinutes.toInt()..limits.advertIntervalMaxMinutes.toInt()
    val FLOOD_INTERVAL_HOURS_RANGE: IntRange
        get() = limits.floodIntervalMinHours.toInt()..limits.floodIntervalMaxHours.toInt()
    val FLOOD_MAX_HOPS_RANGE: IntRange
        get() = limits.floodMaxHopsMin.toInt()..limits.floodMaxHopsMax.toInt()

    data class IdentityValidation(
        val nameTooLong: Boolean = false,
        val latitudeOutOfRange: Boolean = false,
        val longitudeOutOfRange: Boolean = false,
    ) {
        val hasErrors: Boolean get() = nameTooLong || latitudeOutOfRange || longitudeOutOfRange
    }

    data class BehaviorValidation(
        val advertIntervalInvalid: Boolean = false,
        val floodIntervalInvalid: Boolean = false,
        val floodMaxHopsInvalid: Boolean = false,
    ) {
        val hasErrors: Boolean get() = advertIntervalInvalid || floodIntervalInvalid || floodMaxHopsInvalid
    }

    fun validateIdentityFields(name: String?, latitude: Double?, longitude: Double?): IdentityValidation =
        validateRemoteIdentityFields(name, latitude, longitude).let {
            IdentityValidation(
                nameTooLong = it.nameTooLong,
                latitudeOutOfRange = it.latitudeOutOfRange,
                longitudeOutOfRange = it.longitudeOutOfRange,
            )
        }

    fun validateBehaviorFields(advertInterval: Int?, floodInterval: Int?, floodMaxHops: Int?): BehaviorValidation =
        validateRemoteBehaviorFields(advertInterval, floodInterval, floodMaxHops).let {
            BehaviorValidation(
                advertIntervalInvalid = it.advertIntervalInvalid,
                floodIntervalInvalid = it.floodIntervalInvalid,
                floodMaxHopsInvalid = it.floodMaxHopsInvalid,
            )
        }
}

data class IdentitySettingsFields(
    val loaded: Boolean,
    val sectionError: Boolean,
    val name: String,
    val latitudeText: String,
    val longitudeText: String,
    val modified: Boolean,
    val error: RemoteNodeError? = null,
)

data class RadioSettingsFields(
    val loaded: Boolean,
    val sectionError: Boolean,
    val frequencyText: String,
    val bandwidthText: String,
    val spreadingFactorText: String,
    val codingRateText: String,
    val error: RemoteNodeError? = null,
)

data class ContactInfoSettingsFields(
    val loaded: Boolean,
    val sectionError: Boolean,
    val ownerInfo: String,
    val ownerInfoTooLong: Boolean,
    val modified: Boolean,
    val error: RemoteNodeError? = null,
)

fun NodeSettingsController.identitySettingsFields(): IdentitySettingsFields = IdentitySettingsFields(
    loaded = identityLoaded,
    sectionError = identityError,
    name = name.orEmpty(),
    latitudeText = latitude?.toString().orEmpty(),
    longitudeText = longitude?.toString().orEmpty(),
    modified = identitySettingsModified,
    error = identityFailure,
)

fun NodeSettingsController.radioSettingsFields(): RadioSettingsFields = RadioSettingsFields(
    loaded = radioLoaded,
    sectionError = radioError,
    frequencyText = frequency?.toString().orEmpty(),
    bandwidthText = bandwidth?.let { bw -> RadioOptions.formatBandwidthKHz(bw) }.orEmpty(),
    spreadingFactorText = spreadingFactor?.toString().orEmpty(),
    codingRateText = codingRate?.toString().orEmpty(),
    error = radioFailure,
)

fun NodeSettingsController.contactInfoSettingsFields(): ContactInfoSettingsFields = ContactInfoSettingsFields(
    loaded = contactInfoLoaded,
    sectionError = contactInfoError,
    ownerInfo = ownerInfo.orEmpty(),
    ownerInfoTooLong = isOwnerInfoTooLong,
    modified = contactInfoSettingsModified,
    error = contactInfoFailure,
)

data class BehaviorIntervalFields(
    val loaded: Boolean,
    val sectionError: Boolean,
    val advertIntervalText: String,
    val floodAdvertIntervalText: String,
    val floodMaxHopsText: String,
    val modified: Boolean,
    val hiddenFromDiscover: Boolean = false,
    val error: RemoteNodeError? = null,
)

fun RepeaterSettingsController.behaviorIntervalFields(): BehaviorIntervalFields = BehaviorIntervalFields(
    loaded = behaviorLoaded,
    sectionError = behaviorError,
    advertIntervalText = advertIntervalMinutes?.toString().orEmpty(),
    floodAdvertIntervalText = floodAdvertIntervalHours?.toString().orEmpty(),
    floodMaxHopsText = floodMaxHops?.toString().orEmpty(),
    modified = behaviorSettingsModified,
    hiddenFromDiscover = isHiddenFromDiscover,
    error = behaviorFailure,
)
