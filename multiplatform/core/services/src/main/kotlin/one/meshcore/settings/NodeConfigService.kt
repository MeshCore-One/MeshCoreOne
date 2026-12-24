package one.meshcore.settings

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.SelfInfo
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.toMeshBridgeException
import one.meshcore.rust.toRawInt
import one.meshcore.rustffi.toMc1Uuid
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiConfigImportProgressObserver
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_app.ConfigImportStep as RustConfigImportStep
import uniffi.mc1_app.ConfigSections as RustConfigSections
import uniffi.mc1_app.CoordinateField as RustCoordinateField
import uniffi.mc1_app.RadioField as RustRadioField
import uniffi.meshcore.SelfInfo as RustSelfInfo

private const val MICRODEGREES_PER_DEGREE = 1_000_000.0
private const val KHZ_PER_MHZ = 1_000.0
private const val HZ_PER_KHZ = 1_000.0

fun interface IdentityKeyGenerator {
    suspend fun generateIdentity(hexPrefix: String?): KeyGenerationService.GeneratedIdentity
}

internal fun RustSelfInfo.toDomainSelfInfo(): SelfInfo = SelfInfo(
    advertisementType.toRawInt(), txPower.toInt(), maxTxPower.toInt(), publicKey,
    latitudeE6.toDouble() / MICRODEGREES_PER_DEGREE, longitudeE6.toDouble() / MICRODEGREES_PER_DEGREE,
    otherParams.multiAcks.toInt(), otherParams.advertisementLocationPolicy.toInt(),
    otherParams.telemetryModeEnvironment.toInt(), otherParams.telemetryModeLocation.toInt(),
    otherParams.telemetryModeBase.toInt(), otherParams.manualAddContacts,
    radioFrequencyKhz.toDouble() / KHZ_PER_MHZ, radioBandwidthHz.toDouble() / HZ_PER_KHZ,
    radioSpreadingFactor.toInt(), radioCodingRate.toInt(), name,
)

private fun RustCoordinateField.toDomain(): CoordinateField = when (this) {
    RustCoordinateField.PositionLatitude -> CoordinateField.PositionLatitude
    RustCoordinateField.PositionLongitude -> CoordinateField.PositionLongitude
    is RustCoordinateField.ContactLatitude -> CoordinateField.ContactLatitude(name)
    is RustCoordinateField.ContactLongitude -> CoordinateField.ContactLongitude(name)
}

private fun RustRadioField.toDomain(): RadioField = when (this) {
    RustRadioField.FREQUENCY -> RadioField.FREQUENCY
    RustRadioField.BANDWIDTH -> RadioField.BANDWIDTH
    RustRadioField.SPREADING_FACTOR -> RadioField.SPREADING_FACTOR
    RustRadioField.CODING_RATE -> RadioField.CODING_RATE
    RustRadioField.TX_POWER -> RadioField.TX_POWER
}

private fun FfiException.toNodeConfigException(): Exception = when (this) {
    is FfiException.Op -> error.toNodeConfigException()
    is FfiException.Cancelled -> CancellationException("Node config import cancelled", this)
    else -> toMeshBridgeException()
}

@Suppress("CyclomaticComplexMethod")
private fun OpError.toNodeConfigException(): Exception = when (this) {
    is OpError.InvalidPrivateKey -> NodeConfigError.InvalidPrivateKey(hexLength.toInt())
    is OpError.InvalidCoordinate -> NodeConfigError.InvalidCoordinate(field.toDomain())
    is OpError.InvalidRadioSettings -> NodeConfigError.InvalidRadioSettings(field.toDomain())
    is OpError.InvalidChannelSecret -> NodeConfigError.InvalidChannelSecret(index.toInt(), hexLength.toInt())
    is OpError.NoAvailableChannelSlot -> NodeConfigError.NoAvailableChannelSlot(name)
    is OpError.InvalidContactPublicKey -> NodeConfigError.InvalidContactPublicKey(name)
    is OpError.ContactCapacityExceeded -> NodeConfigError.ContactCapacityExceeded(needed.toInt(), available.toInt())
    is OpError.InvalidOutPath -> NodeConfigError.InvalidOutPath(name)
    is OpError.InvalidPathHashMode -> NodeConfigError.InvalidPathHashMode(name, mode.toInt())
    OpError.Cancelled -> CancellationException("Node config import cancelled")
    OpError.Busy -> MeshBridgeException(BridgeErrorCode.COMMAND_FAILED, "Node config operation already in progress")
    else -> toMeshBridgeException()
}

class NodeConfigService(val engine: RustRuntimeHost) {
    private val host: RustRuntimeHost get() = engine

    var isCurrentRuntime: () -> Boolean = { true }

    suspend fun exportConfig(sections: ConfigSections): MeshCoreNodeConfig = NodeConfigJson.decode(
        host.execOp(errorMapper = { it.toNodeConfigException() }) { rt, c ->
            rt.exportNodeConfig(sections.toFfi(), c)
        },
    )

    suspend fun importConfig(
        config: MeshCoreNodeConfig,
        sections: ConfigSections,
        radioID: Uuid,
        onProgress: ((ImportProgress) -> Unit)? = null,
    ): NodeConfigImportRuntime {
        val encoded = NodeConfigJson.encode(config)
        val progressObserver = onProgress?.let { cb ->
            object : FfiConfigImportProgressObserver {
                override fun onProgress(step: RustConfigImportStep, current: UInt, total: UInt) {
                    cb(ImportProgress(step = step.toDomain(), current = current.toInt(), total = total.toInt()))
                }
            }
        }
        host.execOp(errorMapper = { it.toNodeConfigException() }) { rt, c ->
            rt.importNodeConfig(encoded, sections.toFfi(), progressObserver, c)
        }
        val state = host.connectionState.value
        val effectiveRadioId = (state as? EngineConnectionState.Ready)
            ?.radioId
            ?.toMc1Uuid()
            ?: host.fetchActiveRadioId()
            ?: radioID
        val runtime = NodeConfigImportRuntime(this, effectiveRadioId, isCurrentRuntime)
        runtime.requireCurrent()
        return runtime
    }

    suspend fun previewImport(config: MeshCoreNodeConfig, sections: ConfigSections): ImportPreview {
        val encoded = NodeConfigJson.encode(config)
        val overwrites = host.execOp(errorMapper = { it.toNodeConfigException() }) { rt, c ->
            rt.previewNodeConfigImport(encoded, sections.toFfi(), c)
        }
        return ImportPreview(channelsOverwriteExisting = overwrites)
    }

    suspend fun loadDeviceStateForDiff(): NodeConfigDeviceDiff {
        val selfInfo = host.execOp { rt, c -> rt.refreshDeviceInfo(c) }.toDomainSelfInfo()
        return NodeConfigDeviceDiff(
            name = selfInfo.name,
            radio = buildRadioSettings(selfInfo),
            position = MeshCoreNodeConfig.PositionSettings(
                latitude = selfInfo.latitude.toString(),
                longitude = selfInfo.longitude.toString(),
            ),
        )
    }
}

private fun ConfigSections.toFfi(): RustConfigSections = RustConfigSections(
    nodeIdentity = nodeIdentity,
    radioSettings = radioSettings,
    positionSettings = positionSettings,
    otherSettings = otherSettings,
    channels = channels,
    contacts = contacts,
)

private fun RustConfigImportStep.toDomain(): ImportStep = when (this) {
    is RustConfigImportStep.PrivateKey -> ImportStep.PrivateKey
    is RustConfigImportStep.NodeName -> ImportStep.NodeName
    is RustConfigImportStep.Position -> ImportStep.Position
    is RustConfigImportStep.OtherParameters -> ImportStep.OtherParameters
    is RustConfigImportStep.Channel -> ImportStep.Channel(name)
    is RustConfigImportStep.Contact -> ImportStep.Contact(name)
    is RustConfigImportStep.RadioParameters -> ImportStep.RadioParameters
    is RustConfigImportStep.TxPower -> ImportStep.TxPower
}

// Companion-app JSON wire format (distinct from app backup); explicitNulls = false omits absent
// fields except ContactConfig custom_name/out_path which must serialize as null.
@Serializable
data class MeshCoreNodeConfig(
    val name: String? = null,
    @SerialName("public_key") val publicKey: String? = null,
    @SerialName("private_key") val privateKey: String? = null,
    @SerialName("radio_settings") val radioSettings: RadioSettings? = null,
    @SerialName("position_settings") val positionSettings: PositionSettings? = null,
    @SerialName("other_settings") val otherSettings: OtherSettings? = null,
    val channels: List<ChannelConfig>? = null,
    val contacts: List<ContactConfig>? = null,
) {
    override fun toString(): String {
        val redactedKey = if (privateKey != null) "[REDACTED]" else "null"
        return "MeshCoreNodeConfig(name=$name, publicKey=$publicKey, privateKey=$redactedKey, " +
            "radioSettings=$radioSettings, positionSettings=$positionSettings, otherSettings=$otherSettings, " +
            "channels=$channels, contacts=$contacts)"
    }

    @Serializable
    data class RadioSettings(
        val frequency: UInt,
        val bandwidth: UInt,
        @SerialName("spreading_factor") val spreadingFactor: UByte,
        @SerialName("coding_rate") val codingRate: UByte,
        @SerialName("tx_power") val txPower: Byte,
    )

    @Serializable
    data class PositionSettings(val latitude: String, val longitude: String) {
        val isZero: Boolean
            get() = (latitude.toDoubleOrNull() ?: 0.0) == 0.0 && (longitude.toDoubleOrNull() ?: 0.0) == 0.0
    }

    @Serializable
    data class OtherSettings(
        @SerialName("manual_add_contacts") val manualAddContacts: UByte? = null,
        @SerialName("advert_location_policy") val advertLocationPolicy: UByte? = null,
        @SerialName("telemetry_mode_base") val telemetryModeBase: UByte? = null,
        @SerialName("telemetry_mode_location") val telemetryModeLocation: UByte? = null,
        @SerialName("telemetry_mode_environment") val telemetryModeEnvironment: UByte? = null,
        @SerialName("multi_acks") val multiAcks: UByte? = null,
        @SerialName("advertisement_type") val advertisementType: UByte? = null,
    )

    @Serializable
    data class ChannelConfig(val name: String, val secret: String) {
        override fun toString(): String = "ChannelConfig(name=$name, secret=[REDACTED])"
    }

    @Serializable(with = ContactConfigSerializer::class)
    data class ContactConfig(
        val type: UByte,
        val name: String,
        val customName: String? = null,
        val publicKey: String,
        val flags: UByte,
        val latitude: String,
        val longitude: String,
        val lastAdvert: UInt,
        val lastModified: UInt,
        val outPath: String? = null,
        val pathHashMode: UByte? = null,
    )
}

object ContactConfigSerializer : KSerializer<MeshCoreNodeConfig.ContactConfig> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ContactConfig")

    override fun serialize(encoder: Encoder, value: MeshCoreNodeConfig.ContactConfig) {
        val jsonEncoder = encoder as? JsonEncoder ?: error("ContactConfig is JSON-only")
        val obj = buildJsonObject {
            put("type", JsonPrimitive(value.type.toInt()))
            put("name", JsonPrimitive(value.name))
            put("custom_name", value.customName?.let { JsonPrimitive(it) } ?: JsonNull)
            put("public_key", JsonPrimitive(value.publicKey))
            put("flags", JsonPrimitive(value.flags.toInt()))
            put("latitude", JsonPrimitive(value.latitude))
            put("longitude", JsonPrimitive(value.longitude))
            put("last_advert", JsonPrimitive(value.lastAdvert.toLong()))
            put("last_modified", JsonPrimitive(value.lastModified.toLong()))
            put("out_path", value.outPath?.let { JsonPrimitive(it) } ?: JsonNull)
            value.pathHashMode?.let { put("path_hash_mode", JsonPrimitive(it.toInt())) }
        }
        jsonEncoder.encodeJsonElement(obj)
    }

    override fun deserialize(decoder: Decoder): MeshCoreNodeConfig.ContactConfig {
        val jsonDecoder = decoder as? JsonDecoder ?: error("ContactConfig is JSON-only")
        val obj: JsonObject = jsonDecoder.decodeJsonElement().jsonObject
        return MeshCoreNodeConfig.ContactConfig(
            type = obj.getValue("type").jsonPrimitive.int.toUByte(),
            name = obj.getValue("name").jsonPrimitive.content,
            customName = obj["custom_name"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
            publicKey = obj.getValue("public_key").jsonPrimitive.content,
            flags = obj.getValue("flags").jsonPrimitive.int.toUByte(),
            latitude = obj.getValue("latitude").jsonPrimitive.content,
            longitude = obj.getValue("longitude").jsonPrimitive.content,
            lastAdvert = obj.getValue("last_advert").jsonPrimitive.long.toUInt(),
            lastModified = obj.getValue("last_modified").jsonPrimitive.long.toUInt(),
            outPath = obj["out_path"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
            pathHashMode = obj["path_hash_mode"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.int?.toUByte(),
        )
    }
}
