package one.meshcore.remotenode

import one.meshcore.settings.RadioOptions
import one.meshcore.time.parseUtcCliClockEpochSeconds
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

@OptIn(kotlin.time.ExperimentalTime::class)
class NodeSettingsController(
    private val sendCommand: suspend (command: String, timeout: Duration) -> String,
    private val sendRawCommand: suspend (command: String, timeout: Duration) -> String,
    private val nowEpochSeconds: () -> Long = { kotlin.time.Clock.System.now().epochSeconds },
) {
    var onPreFetchNodeInfo: (suspend () -> Unit)? = null

    var firmwareVersion: String? = null
        internal set
    private var deviceTimeUtc: String? = null
    var deviceInfoError: Boolean = false
        internal set
    var deviceInfoFailure: RemoteNodeError? = null
        internal set
    val deviceInfoLoaded: Boolean get() = deviceTimeUtc != null
    val deviceTimeUtcString: String? get() = deviceTimeUtc
    val deviceTimeEpochSeconds: Long?
        get() = deviceTimeUtc?.let { NodeSettingsResponseParser.utcEpochSeconds(it) }
    var clockDriftSeconds: Double? = null
        private set

    var name: String? = null
    var latitude: Double? = null
    var longitude: Double? = null
    var originalName: String? = null
        internal set
    var originalLatitude: Double? = null
        internal set
    var originalLongitude: Double? = null
        internal set
    var identityError: Boolean = false
        internal set
    var identityFailure: RemoteNodeError? = null
        internal set
    var identityValidation: NodeSettingsValidation.IdentityValidation? = null
        private set
    val identityLoaded: Boolean
        get() = originalName != null || originalLatitude != null || originalLongitude != null
    val identitySettingsModified: Boolean
        get() = identityLoaded &&
            (
                (name != null && name != originalName) ||
                    (latitude != null && latitude != originalLatitude) ||
                    (longitude != null && longitude != originalLongitude)
                )

    var frequency: Double? = null
    var bandwidth: Double? = null
    var spreadingFactor: Int? = null
    var codingRate: Int? = null
    var radioError: Boolean = false
        internal set
    var radioFailure: RemoteNodeError? = null
        internal set
    val radioSettingsModified: Boolean
        get() = radioLoaded &&
            (
                (frequency != null && frequency != originalFrequency) ||
                    (bandwidth != null && bandwidth != originalBandwidth) ||
                    (spreadingFactor != null && spreadingFactor != originalSpreadingFactor) ||
                    (codingRate != null && codingRate != originalCodingRate)
                )
    val radioLoaded: Boolean
        get() = originalFrequency != null ||
            originalBandwidth != null ||
            originalSpreadingFactor != null ||
            originalCodingRate != null
    private var originalFrequency: Double? = null
    private var originalBandwidth: Double? = null
    private var originalSpreadingFactor: Int? = null
    private var originalCodingRate: Int? = null

    var ownerInfo: String? = null
    var originalOwnerInfo: String? = null
        internal set
    var contactInfoError: Boolean = false
        private set
    var contactInfoFailure: RemoteNodeError? = null
        private set
    val contactInfoLoaded: Boolean get() = originalOwnerInfo != null
    val contactInfoSettingsModified: Boolean
        get() = contactInfoLoaded && ownerInfo != originalOwnerInfo
    val ownerInfoCharCount: Int get() = ownerInfoCharacterCount(ownerInfo ?: "")
    val isOwnerInfoTooLong: Boolean
        get() = ownerInfoCharCount > NodeSettingsValidation.OWNER_INFO_MAX_LENGTH

    var newPassword: String = ""
    var confirmPassword: String = ""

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
        firmwareVersion?.let { this.firmwareVersion = it }
        name?.let {
            adoptSettingsReading(this.name, originalName, it) { reading ->
                this.name = reading
                originalName = reading
            }
        }
        ownerInfo?.let {
            val display = NodeSettingsResponseParser.displayOwnerInfo(it)
            contactInfoError = false
            contactInfoFailure = null
            adoptSettingsReading(this.ownerInfo, originalOwnerInfo, display) { reading ->
                this.ownerInfo = reading
                originalOwnerInfo = reading
            }
        }
    }

    fun applyDeviceTime(raw: String) {
        val text = NodeSettingsResponseParser.clockResponseText(raw) ?: return
        deviceTimeUtc = text
        clockDriftSeconds = NodeSettingsResponseParser.clockDriftSeconds(text, nowEpochSeconds())
    }

    suspend fun fetchDeviceInfo() {
        deviceInfoError = false
        deviceInfoFailure = null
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
            val reply = parsedReply("clock")
            (reply as? CliResponse.DeviceTime)?.let { applyDeviceTime(it.v1) }
        }.failureOrNull()
        val failure = versionFailure ?: clockFailure
        deviceInfoFailure = failure
        deviceInfoError = failure != null
    }

    suspend fun syncTime(): SyncTimeResult = try {
        val response = sendAndWait("clock sync")
        when (val outcome = NodeSettingsResponseParser.classifyClockSyncResponse(response)) {
            is NodeSettingsResponseParser.ClockSyncOutcome.Synced -> {
                if (NodeSettingsResponseParser.clockResponseText(response) != null) {
                    applyDeviceTime(response)
                } else {
                    clockDriftSeconds = null
                }
                SyncTimeResult.Synced
            }
            is NodeSettingsResponseParser.ClockSyncOutcome.ClockAhead -> SyncTimeResult.ClockAhead
            is NodeSettingsResponseParser.ClockSyncOutcome.Failed -> SyncTimeResult.Failed(outcome.message)
            is NodeSettingsResponseParser.ClockSyncOutcome.Unexpected -> SyncTimeResult.Unexpected(outcome.response)
        }
    } catch (e: RemoteNodeError) {
        SyncTimeResult.TransportError(e)
    }

    suspend fun fetchIdentity() {
        identityError = false
        identityFailure = null
        if (originalName == null) onPreFetchNodeInfo?.invoke()
        val nameFailure = if (originalName == null) {
            runSettingsFetchResult {
                (parsedReply("get name") as? CliResponse.Name)?.let {
                    adoptSettingsReading(name, originalName, it.v1) { reading ->
                        name = reading
                        originalName = reading
                    }
                }
            }.failureOrNull()
        } else {
            null
        }
        val latitudeFailure = runSettingsFetchResult {
            (parsedReply("get lat") as? CliResponse.Latitude)?.let {
                adoptSettingsReading(latitude, originalLatitude, it.v1) { reading ->
                    latitude = reading
                    originalLatitude = reading
                }
            }
        }.failureOrNull()
        val longitudeFailure = runSettingsFetchResult {
            (parsedReply("get lon") as? CliResponse.Longitude)?.let {
                adoptSettingsReading(longitude, originalLongitude, it.v1) { reading ->
                    longitude = reading
                    originalLongitude = reading
                }
            }
        }.failureOrNull()
        val failure = nameFailure ?: latitudeFailure ?: longitudeFailure
        identityFailure = failure
        identityError = failure != null
    }

    suspend fun applyIdentitySettings(): SettingsApplyResult {
        val validation = NodeSettingsValidation.validateIdentityFields(name, latitude, longitude)
        identityValidation = validation
        if (validation.hasErrors) return SettingsApplyResult.InvalidFields
        val currentName = name
        val currentLat = latitude
        val currentLon = longitude
        return try {
            var allOk = true
            if (currentName != null && currentName != originalName) {
                if (commandSucceeded("set name $currentName")) originalName = currentName else allOk = false
            }
            if (currentLat != null && currentLat != originalLatitude) {
                if (commandSucceeded("set lat $currentLat")) originalLatitude = currentLat else allOk = false
            }
            if (currentLon != null && currentLon != originalLongitude) {
                if (commandSucceeded("set lon $currentLon")) originalLongitude = currentLon else allOk = false
            }
            if (allOk) SettingsApplyResult.Applied else SettingsApplyResult.PartialFailure
        } catch (e: RemoteNodeError) {
            SettingsApplyResult.TransportError(e)
        }
    }

    suspend fun fetchRadioSettings() {
        radioError = false
        radioFailure = null
        val failure = runSettingsFetchResult {
            (parsedReply("get radio") as? CliResponse.Radio)?.let(::adoptRadio)
        }.failureOrNull()
        radioFailure = failure
        radioError = failure != null
    }

    private fun adoptRadio(radio: CliResponse.Radio) {
        adoptSettingsReading(frequency, originalFrequency, radio.frequency) {
            frequency = it
            originalFrequency = it
        }
        adoptSettingsReading(bandwidth, originalBandwidth, RadioOptions.nearestBandwidthKHz(radio.bandwidth)) {
            bandwidth = it
            originalBandwidth = it
        }
        adoptSettingsReading(spreadingFactor, originalSpreadingFactor, radio.spreadingFactor) {
            spreadingFactor = it
            originalSpreadingFactor = it
        }
        adoptSettingsReading(codingRate, originalCodingRate, radio.codingRate) {
            codingRate = it
            originalCodingRate = it
        }
    }

    suspend fun applyRadioSettings(): SettingsApplyResult {
        val freq = frequency
        val bw = bandwidth
        val sf = spreadingFactor
        val cr = codingRate
        return when {
            freq == null || bw == null || sf == null || cr == null -> SettingsApplyResult.NotLoaded
            else -> try {
                if (commandSucceeded("set radio $freq,$bw,$sf,$cr")) {
                    originalFrequency = freq
                    originalBandwidth = bw
                    originalSpreadingFactor = sf
                    originalCodingRate = cr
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
        contactInfoError = false
        contactInfoFailure = null
        val hadOriginal = originalOwnerInfo != null
        if (!hadOriginal) onPreFetchNodeInfo?.invoke()
        if (!hadOriginal && originalOwnerInfo != null) return
        val failure = runSettingsFetchResult {
            (parsedReply("get owner.info") as? CliResponse.OwnerInfo)
                ?.let {
                    val display = NodeSettingsResponseParser.displayOwnerInfo(it.v1)
                    adoptSettingsReading(ownerInfo, originalOwnerInfo, display) { reading ->
                        ownerInfo = reading
                        originalOwnerInfo = reading
                    }
                }
        }.failureOrNull()
        contactInfoFailure = failure
        contactInfoError = failure != null
    }

    suspend fun applyContactInfoSettings(): SettingsApplyResult {
        if (isOwnerInfoTooLong) return SettingsApplyResult.InvalidFields
        return try {
            val sent = ownerInfo ?: ""
            val normalized = NodeSettingsResponseParser.displayOwnerInfo(sent)
            val wire = NodeSettingsResponseParser.wireOwnerInfo(normalized)
            if (commandSucceeded("set owner.info $wire")) {
                if (ownerInfo == sent) ownerInfo = normalized
                originalOwnerInfo = normalized
                SettingsApplyResult.Applied
            } else {
                SettingsApplyResult.PartialFailure
            }
        } catch (e: RemoteNodeError) {
            SettingsApplyResult.TransportError(e)
        }
    }

    suspend fun changePassword(): PasswordApplyResult {
        if (newPassword.isEmpty()) return PasswordApplyResult.Empty
        if (newPassword != confirmPassword) return PasswordApplyResult.Mismatch
        val sent = newPassword
        return try {
            val response = sendAndWait("password $sent", rawMatching = true)
            if (NodeSettingsResponseParser.isPasswordChangeSuccessful(response)) {
                if (newPassword == sent && confirmPassword == sent) {
                    newPassword = ""
                    confirmPassword = ""
                }
                PasswordApplyResult.Applied
            } else {
                PasswordApplyResult.Failed
            }
        } catch (e: RemoteNodeError) {
            PasswordApplyResult.TransportError(e)
        }
    }

    suspend fun reboot(): ActionResult = try {
        sendAndWait(REBOOT_COMMAND, RemoteOperationTimeoutPolicy.FIRE_AND_FORGET_CLI)
        ActionResult.Sent
    } catch (_: RemoteNodeError.Timeout) {
        ActionResult.Sent
    } catch (e: RemoteNodeError) {
        ActionResult.TransportError(e)
    }

    suspend fun forceAdvert(): AdvertResult = try {
        val response = sendAndWait(ADVERT_COMMAND)
        when (val parsed = parseRemoteCliResponse(response)) {
            is CliResponse.Ok -> AdvertResult.Sent
            is CliResponse.Error ->
                AdvertResult.Failed(parsed.v1.removePrefix(CLI_ERROR_PREFIX).ifBlank { parsed.v1 })
            is CliResponse.UnknownCommand -> AdvertResult.Failed(parsed.v1)
            else -> AdvertResult.Unexpected(response)
        }
    } catch (e: RemoteNodeError) {
        AdvertResult.TransportError(e)
    }

    private companion object {
        const val REBOOT_COMMAND = "reboot"
        const val ADVERT_COMMAND = "advert"
        const val CLI_ERROR_PREFIX = "ERR: "
    }
}

fun ownerInfoCharacterCount(text: String): Int = NodeSettingsResponseParser.wireOwnerInfo(text).encodeToByteArray().size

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

object NodeSettingsResponseParser {
    fun clockResponseText(text: String): String? = CLOCK_REGEX.find(text)?.value

    fun utcEpochSeconds(response: String): Long? {
        val match = CLOCK_REGEX.find(response) ?: return null
        val (time, date) = match.destructured
        val (hour, minute) = time.split(":").let { it[0].toInt() to it[1].toInt() }
        val parts = date.split("/")
        val day = parts[0].toInt()
        val month = parts[1].toInt()
        val year = parts[2].toInt()
        return parseUtcCliClockEpochSeconds(year, month, day, hour, minute)
    }

    fun clockDriftSeconds(fromClockResponse: String, nowEpochSeconds: Long): Double? {
        val node = utcEpochSeconds(fromClockResponse) ?: return null
        return (node - nowEpochSeconds).toDouble()
    }

    sealed interface ClockSyncOutcome {
        data object Synced : ClockSyncOutcome

        data object ClockAhead : ClockSyncOutcome

        data class Failed(val message: String) : ClockSyncOutcome

        data class Unexpected(val response: String) : ClockSyncOutcome
    }

    fun classifyClockSyncResponse(response: String): ClockSyncOutcome =
        when (val parsed = parseRemoteCliResponse(response)) {
            is CliResponse.Ok -> ClockSyncOutcome.Synced
            is CliResponse.Error ->
                if (parsed.v1.contains(CLOCK_AHEAD_FRAGMENT)) {
                    ClockSyncOutcome.ClockAhead
                } else {
                    ClockSyncOutcome.Failed(parsed.v1.replace(CLI_ERROR_PREFIX, ""))
                }

            else -> ClockSyncOutcome.Unexpected(response)
        }

    fun isPasswordChangeSuccessful(response: String): Boolean = when (val parsed = parseRemoteCliResponse(response)) {
        is CliResponse.Ok -> true
        is CliResponse.Raw -> parsed.v1.startsWith(PASSWORD_CHANGED_PREFIX)
        else -> false
    }

    fun displayOwnerInfo(wire: String): String = wire
        .replace("\r\n", OWNER_INFO_DISPLAY_SEPARATOR)
        .replace("\r", OWNER_INFO_DISPLAY_SEPARATOR)
        .replace(OWNER_INFO_WIRE_SEPARATOR, OWNER_INFO_DISPLAY_SEPARATOR)

    fun wireOwnerInfo(display: String): String = display
        .replace("\r\n", OWNER_INFO_DISPLAY_SEPARATOR)
        .replace("\r", OWNER_INFO_DISPLAY_SEPARATOR)
        .replace(OWNER_INFO_DISPLAY_SEPARATOR, OWNER_INFO_WIRE_SEPARATOR)

    private val CLOCK_REGEX = Regex("""(\d{1,2}:\d{2}) - (\d{1,2}/\d{1,2}/\d{4}) UTC""")
    private const val CLOCK_AHEAD_FRAGMENT = "clock cannot go backwards"
    private const val CLI_ERROR_PREFIX = "ERR: "
    private const val PASSWORD_CHANGED_PREFIX = "password now:"
    private const val OWNER_INFO_WIRE_SEPARATOR = "|"
    private const val OWNER_INFO_DISPLAY_SEPARATOR = "\n"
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
