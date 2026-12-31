package one.meshcore.settings

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.RegionalAreas
import one.meshcore.meshcore.SelfInfo
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore
import kotlin.math.roundToLong

data class NodeRadioSettings(
    val frequency: UInt,
    val bandwidth: UInt,
    val spreadingFactor: UByte,
    val codingRate: UByte,
    val txPower: Byte,
)

data class NodePositionSettings(val latitude: String, val longitude: String) {
    val isZero: Boolean
        get() = (latitude.toDoubleOrNull() ?: 0.0) == 0.0 && (longitude.toDoubleOrNull() ?: 0.0) == 0.0
}

data class NodeConfigPreview(
    val rawJson: String,
    val name: String? = null,
    val hasIdentity: Boolean = name != null,
    val hasPrivateKey: Boolean = false,
    val radioSettings: NodeRadioSettings? = null,
    val positionSettings: NodePositionSettings? = null,
    val hasOtherSettings: Boolean = false,
    val channelCount: Int? = null,
    val contactCount: Int? = null,
)

fun parseNodeConfigPreview(rawJson: String): NodeConfigPreview {
    val obj = Json.parseToJsonElement(rawJson) as? JsonObject
        ?: throw SerializationException("Node config JSON must be an object")
    val name = obj.stringOrNull("name")
    val hasIdentity = name != null || obj.hasNonNull("public_key") || obj.hasNonNull("private_key")
    val hasPrivateKey = obj.hasNonNull("private_key")
    val radioSettings = obj.objectOrNull("radio_settings")?.let { radio ->
        val frequency = radio.longOrNull("frequency")?.takeIf { it in 0..UInt.MAX_VALUE.toLong() }?.toUInt()
            ?: return@let null
        val bandwidth = radio.longOrNull("bandwidth")?.takeIf { it in 0..UInt.MAX_VALUE.toLong() }?.toUInt()
            ?: return@let null
        val sf = radio.intOrNull("spreading_factor")?.takeIf { it in 0..UByte.MAX_VALUE.toInt() }?.toUByte()
            ?: return@let null
        val cr = radio.intOrNull("coding_rate")?.takeIf { it in 0..UByte.MAX_VALUE.toInt() }?.toUByte()
            ?: return@let null
        val txPower = radio.intOrNull("tx_power")?.takeIf { it in Byte.MIN_VALUE..Byte.MAX_VALUE }?.toByte()
            ?: return@let null
        NodeRadioSettings(
            frequency = frequency,
            bandwidth = bandwidth,
            spreadingFactor = sf,
            codingRate = cr,
            txPower = txPower,
        )
    }
    val positionSettings = obj.objectOrNull("position_settings")?.let { pos ->
        val lat = pos.stringOrNull("latitude") ?: return@let null
        val lon = pos.stringOrNull("longitude") ?: return@let null
        NodePositionSettings(latitude = lat, longitude = lon)
    }
    val hasOtherSettings = obj.hasNonNull("other_settings")
    val channelCount = obj.arrayOrNull("channels")?.size
    val contactCount = obj.arrayOrNull("contacts")?.size
    return NodeConfigPreview(
        rawJson = rawJson,
        name = name,
        hasIdentity = hasIdentity,
        hasPrivateKey = hasPrivateKey,
        radioSettings = radioSettings,
        positionSettings = positionSettings,
        hasOtherSettings = hasOtherSettings,
        channelCount = channelCount,
        contactCount = contactCount,
    )
}

private fun JsonObject.hasNonNull(key: String): Boolean {
    val element = this[key] ?: return false
    return element !is JsonNull
}

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.intOrNull(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

private fun JsonObject.longOrNull(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toLongOrNull()

private fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.arrayOrNull(key: String): JsonArray? = this[key] as? JsonArray

data class NodeConfigDeviceDiff(
    val name: String?,
    val radio: NodeRadioSettings?,
    val position: NodePositionSettings?,
    val isCurrent: () -> Boolean = { true },
)

enum class ConfigImportConfirmKind {
    ADD,

    OVERWRITE,

    MIXED,

    DEFAULT,
}

fun autoSelectSections(config: NodeConfigPreview): ConfigSections = ConfigSections(
    nodeIdentity = config.hasIdentity,
    radioSettings = config.radioSettings != null,
    positionSettings = config.positionSettings != null && !config.positionSettings.isZero,
    otherSettings = config.hasOtherSettings,
    channels = config.channelCount != null,
    contacts = config.contactCount != null,
)

fun configImportConfirmKind(sections: ConfigSections, channelsWouldOverwrite: Boolean): ConfigImportConfirmKind {
    val hasOverwrite = sections.radioSettings ||
        sections.nodeIdentity ||
        sections.positionSettings ||
        sections.otherSettings ||
        (sections.channels && channelsWouldOverwrite)
    val hasAdditive = sections.channels || sections.contacts
    return when {
        !hasOverwrite && hasAdditive -> ConfigImportConfirmKind.ADD
        hasOverwrite && !hasAdditive -> ConfigImportConfirmKind.OVERWRITE
        hasOverwrite && hasAdditive -> ConfigImportConfirmKind.MIXED
        else -> ConfigImportConfirmKind.DEFAULT
    }
}

fun formatRadioSettingsForDisplay(radio: NodeRadioSettings): String {
    val freqMhz = radio.frequency.toDouble() / KHZ_PER_MHZ
    val bwKhz = radio.bandwidth.toDouble() / HZ_PER_KHZ
    val freqText = formatTrimmed(freqMhz, maxFraction = FREQ_MAX_FRACTION)
    val bwText = formatTrimmed(bwKhz, maxFraction = BW_MAX_FRACTION)
    return "$freqText MHz, BW $bwText kHz, SF ${radio.spreadingFactor}, CR ${radio.codingRate}"
}

fun nodeConfigExportBasename(deviceNodeName: String?, configName: String?, timestamp: String): String {
    val raw = deviceNodeName ?: configName ?: FALLBACK_NODE_NAME
    val sanitized = sanitizeNodeNameForFilename(raw)
    return "${sanitized}_meshcore_config_$timestamp"
}

fun sanitizeNodeNameForFilename(name: String): String {
    val replaced = name.map { ch ->
        if (ch.isLetterOrDigit() || ch == '_' || ch == '-') ch else '_'
    }.joinToString("")
    return replaced.trim('_').ifEmpty { FALLBACK_NODE_NAME }
}

private fun formatTrimmed(value: Double, maxFraction: Int): String {
    val asLong = value.toLong()
    if (value == asLong.toDouble()) return asLong.toString()
    val factor = POW10[maxFraction.coerceIn(0, POW10.lastIndex)]
    val scaled = kotlin.math.round(value * factor) / factor
    val text = scaled.toString()
    return if (text.contains('.')) text.trimEnd('0').trimEnd('.') else text
}

private const val FALLBACK_NODE_NAME = "unknown"
private const val KHZ_PER_MHZ = 1000.0
private const val HZ_PER_KHZ = 1000.0
private const val FREQ_MAX_FRACTION = 3
private const val BW_MAX_FRACTION = 1
private val POW10 = doubleArrayOf(1.0, 10.0, 100.0, 1_000.0, 10_000.0)

object PresetLocationPolicy {
    enum class ResolveKind {
        APPEAR,
        USER_INITIATED,
    }

    enum class UseMyLocationAction {
        RESOLVE,
        WAIT_FOR_AUTHORIZATION,
        OPEN_SETTINGS,
    }

    enum class AfterAuthorizationWait {
        RESOLVE,
        OPEN_SETTINGS,
        NONE,
    }

    fun isIncomplete(selection: RegionSelection?): Boolean {
        if (selection == null) return true
        return RegionalAreas.showsSubdivisionPicker(selection.countryCode) &&
            selection.administrativeAreaCode == null
    }

    fun shouldExpandOnRadio(authorized: Boolean, selection: RegionSelection?): Boolean =
        !authorized && isIncomplete(selection)

    fun shouldResolveOnAppear(authorized: Boolean, source: RegionSource?): Boolean =
        authorized && source != RegionSource.MANUAL

    fun shouldCommitAppearResult(currentSource: RegionSource?): Boolean = currentSource != RegionSource.MANUAL

    fun committedSelection(current: RegionSelection?, result: RegionSelection?, kind: ResolveKind): RegionSelection? {
        if (result == null) return current
        return when (kind) {
            ResolveKind.APPEAR -> if (shouldCommitAppearResult(current?.source)) result else current
            ResolveKind.USER_INITIATED -> result
        }
    }

    fun useMyLocationAction(status: LocationAuthorizationStatus): UseMyLocationAction = when (status) {
        LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE,
        LocationAuthorizationStatus.AUTHORIZED_ALWAYS,
        -> UseMyLocationAction.RESOLVE
        LocationAuthorizationStatus.NOT_DETERMINED -> UseMyLocationAction.WAIT_FOR_AUTHORIZATION
        LocationAuthorizationStatus.DENIED,
        LocationAuthorizationStatus.RESTRICTED,
        -> UseMyLocationAction.OPEN_SETTINGS
    }

    fun actionAfterAuthorizationWait(status: LocationAuthorizationStatus): AfterAuthorizationWait = when (status) {
        LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE,
        LocationAuthorizationStatus.AUTHORIZED_ALWAYS,
        -> AfterAuthorizationWait.RESOLVE
        LocationAuthorizationStatus.DENIED,
        LocationAuthorizationStatus.RESTRICTED,
        -> AfterAuthorizationWait.OPEN_SETTINGS
        LocationAuthorizationStatus.NOT_DETERMINED -> AfterAuthorizationWait.NONE
    }

    fun shouldPresentLookupMiss(kind: ResolveKind, requestInProgress: Boolean): Boolean =
        kind == ResolveKind.USER_INITIATED && !requestInProgress
}

data class RadioDeviceSnapshot(
    val frequencyKHz: Long,
    val bandwidthHz: Long,
    val spreadingFactor: Int,
    val codingRate: Int,
    val txPower: Int? = null,
    val maxTxPower: Int = DEFAULT_MAX_TX_POWER,
    val firmwareVersion: Int = 0,
    val firmwareVersionString: String = "",
    val manufacturerName: String = "",
    val buildDate: String = "",
    val maxContacts: Int = 0,
    val maxChannels: Int = 0,
    val clientRepeat: Boolean = false,
    val preRepeatFrequencyKHz: Long? = null,
    val appliedRadioPresetID: String? = null,
) {
    val supportsTraceHashSizeOverride: Boolean
        get() = firmwareVersion >= TRACE_HASH_OVERRIDE_MIN_FIRMWARE_VERSION ||
            FirmwareVersion.isAtLeast(
                firmwareVersionString,
                major = TRACE_HASH_OVERRIDE_MAJOR,
                minor = TRACE_HASH_OVERRIDE_MINOR,
            )

    val supportsClientRepeat: Boolean
        get() = firmwareVersion >= CLIENT_REPEAT_MIN_FIRMWARE_VERSION

    val supportsDefaultFloodScope: Boolean
        get() = firmwareVersion >= DEFAULT_FLOOD_SCOPE_MIN_FIRMWARE_VERSION

    val supportsRadioCli: Boolean
        get() = firmwareVersion >= RADIO_CLI_MIN_FIRMWARE_VERSION

    val supportsAdHocRepeaterRequest: Boolean
        get() = firmwareVersion >= AD_HOC_REPEATER_MIN_FIRMWARE_VERSION ||
            FirmwareVersion.isAtLeast(
                firmwareVersionString,
                major = AD_HOC_REPEATER_MAJOR,
                minor = AD_HOC_REPEATER_MINOR,
            )

    companion object {
        const val DEFAULT_MAX_TX_POWER = 20

        private const val TRACE_HASH_OVERRIDE_MIN_FIRMWARE_VERSION = 9
        private const val TRACE_HASH_OVERRIDE_MAJOR = 1
        private const val TRACE_HASH_OVERRIDE_MINOR = 11
        private const val CLIENT_REPEAT_MIN_FIRMWARE_VERSION = 9
        private const val DEFAULT_FLOOD_SCOPE_MIN_FIRMWARE_VERSION = 11
        private const val RADIO_CLI_MIN_FIRMWARE_VERSION = 14
        private const val AD_HOC_REPEATER_MIN_FIRMWARE_VERSION = 13
        private const val AD_HOC_REPEATER_MAJOR = 1
        private const val AD_HOC_REPEATER_MINOR = 16
    }
}

data class RadioPreset(
    val id: String,
    val name: String,
    val region: RadioRegion,
    val frequencyMHz: Double,
    val bandwidthKHz: Double,
    val spreadingFactor: Int,
    val codingRate: Int,
    val repeatSectionHeader: String? = null,
    val pathHashSize: Int? = null,
) {
    val frequencyKHz: Long
        get() = (frequencyMHz * KHZ_PER_MHZ).roundToLong()

    val bandwidthHz: Long
        get() = (bandwidthKHz * HZ_PER_KHZ).roundToLong()

    val pathHashMode: Int?
        get() = pathHashSize?.let { it - 1 }
}

fun formatThousandths(value: Double): String {
    val rounded = (value * THOUSANDTHS_SCALE).roundToLong() / THOUSANDTHS_SCALE
    return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
}

fun RadioPreset.detailLine(): String = "${formatThousandths(frequencyMHz)} MHz, SF$spreadingFactor, CR$codingRate"

private const val THOUSANDTHS_SCALE = 1000.0

data class ConfigSections(
    val nodeIdentity: Boolean = false,
    val radioSettings: Boolean = false,
    val positionSettings: Boolean = false,
    val otherSettings: Boolean = false,
    val channels: Boolean = false,
    val contacts: Boolean = false,
) {
    val allSelected: Boolean
        get() = nodeIdentity && radioSettings && positionSettings && otherSettings && channels && contacts

    val anySectionSelected: Boolean
        get() = nodeIdentity || radioSettings || positionSettings || otherSettings || channels || contacts

    fun selectAll(): ConfigSections = ConfigSections(true, true, true, true, true, true)

    fun deselectAll(): ConfigSections = ConfigSections()
}

@Inject
@SingleIn(AppScope::class)
class DeviceLocationPreferences(private val store: PreferencesStore) {
    suspend fun isAutoUpdateLocationEnabled(radioId: String): Boolean =
        store.getBoolean(autoUpdateLocationKey(radioId)) ?: DEFAULT_AUTO_UPDATE_LOCATION

    suspend fun setAutoUpdateLocationEnabled(enabled: Boolean, radioId: String) {
        store.putBoolean(autoUpdateLocationKey(radioId), enabled)
    }

    suspend fun gpsSource(radioId: String): GpsSource =
        GpsSource.fromRaw(store.getString(gpsSourceKey(radioId))) ?: DEFAULT_GPS_SOURCE

    suspend fun hasSetGpsSource(radioId: String): Boolean = store.getString(gpsSourceKey(radioId)) != null

    suspend fun setGpsSource(source: GpsSource, radioId: String) {
        store.putString(gpsSourceKey(radioId), source.rawValue)
    }

    suspend fun clear(radioId: String) {
        store.remove(autoUpdateLocationKey(radioId))
        store.remove(gpsSourceKey(radioId))
    }

    private fun autoUpdateLocationKey(radioId: String) = "$KEY_PREFIX$radioId.autoUpdateLocation"

    private fun gpsSourceKey(radioId: String) = "$KEY_PREFIX$radioId.gpsSource"

    companion object {
        const val DEFAULT_AUTO_UPDATE_LOCATION = false
        val DEFAULT_GPS_SOURCE = GpsSource.PHONE

        private const val KEY_PREFIX = "device."
    }
}

fun buildRadioSettings(info: SelfInfo): NodeRadioSettings = NodeRadioSettings(
    frequency = (info.radioFrequency * KHZ_PER_MHZ).roundToLong().toUInt(),
    bandwidth = (info.radioBandwidth * HZ_PER_KHZ).roundToLong().toUInt(),
    spreadingFactor = info.radioSpreadingFactor.toUByte(),
    codingRate = info.radioCodingRate.toUByte(),
    txPower = info.txPower.toByte(),
)

sealed interface CoordinateField {
    data object PositionLatitude : CoordinateField
    data object PositionLongitude : CoordinateField
    data class ContactLatitude(val name: String) : CoordinateField
    data class ContactLongitude(val name: String) : CoordinateField
}

enum class RadioField { FREQUENCY, BANDWIDTH, SPREADING_FACTOR, CODING_RATE, TX_POWER }

sealed class NodeConfigError(message: String) : Exception(message) {
    data class InvalidPrivateKey(val hexLength: Int) : NodeConfigError("Invalid private key (hex length $hexLength)")
    data class InvalidCoordinate(val field: CoordinateField) : NodeConfigError("Invalid coordinate: $field")
    data class InvalidRadioSettings(val field: RadioField) : NodeConfigError("Invalid radio setting: $field")
    data class InvalidChannelSecret(val index: Int, val hexLength: Int) :
        NodeConfigError("Invalid channel secret at $index (hex length $hexLength)")

    data class NoAvailableChannelSlot(val name: String) : NodeConfigError("No free channel slot for '$name'")
    data class InvalidContactPublicKey(val name: String) : NodeConfigError("Invalid contact public key for '$name'")
    data class ContactCapacityExceeded(val needed: Int, val available: Int) :
        NodeConfigError("Contact capacity exceeded: needed $needed, available $available")

    data class InvalidOutPath(val name: String) : NodeConfigError("Invalid out-path for '$name'")
    data class InvalidPathHashMode(val name: String, val mode: Int) :
        NodeConfigError("Invalid path-hash mode $mode for '$name'")
}

data class NodeConfigImportRuntime(
    val service: NodeConfigService,
    val radioId: Uuid,
    val isCurrent: () -> Boolean = { true },
) {
    fun requireCurrent() {
        if (!isCurrent()) throw CancellationException("Configuration import connection changed")
    }
}

sealed interface ImportStep {
    data object Position : ImportStep
    data object OtherParameters : ImportStep
    data object PrivateKey : ImportStep
    data object NodeName : ImportStep
    data object RadioParameters : ImportStep
    data object TxPower : ImportStep
    data class Channel(val name: String) : ImportStep
    data class Contact(val name: String) : ImportStep
}

data class ImportProgress(val step: ImportStep, val current: Int, val total: Int)

data class ImportPreview(val channelsOverwriteExisting: Boolean)
