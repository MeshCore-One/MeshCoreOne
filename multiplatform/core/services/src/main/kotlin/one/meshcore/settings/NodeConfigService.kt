package one.meshcore.settings

import kotlinx.coroutines.CancellationException
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.SelfInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.radioIdOrNull
import one.meshcore.rust.toMeshBridgeException
import one.meshcore.rust.toRawInt
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiConfigImportProgressObserver
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_app.ConfigImportStep as RustConfigImportStep
import uniffi.mc1_app.ConfigSections as RustConfigSections
import uniffi.mc1_app.CoordinateField as RustCoordinateField
import uniffi.mc1_app.RadioField as RustRadioField
import uniffi.mc1_ffi.SelfInfo as RustSelfInfo

private const val MICRODEGREES_PER_DEGREE = 1_000_000.0
private const val KHZ_PER_MHZ = 1_000.0
private const val HZ_PER_KHZ = 1_000.0

fun interface IdentityKeyGenerator {
    suspend fun generateIdentity(hexPrefix: String?): KeyGenerationService.GeneratedIdentity
}

internal fun RustSelfInfo.toDomainSelfInfo(): SelfInfo = SelfInfo(
    advertisementType.toRawInt(), txPower.toInt(), maxTxPower.toInt(), publicKey.toImmutableBytes(),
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

    suspend fun exportConfigJson(sections: ConfigSections): String =
        host.execOp(errorMapper = { it.toNodeConfigException() }) { rt, c ->
            rt.exportNodeConfig(sections.toFfi(), c)
        }

    suspend fun importConfig(
        rawJson: String,
        sections: ConfigSections,
        radioID: Uuid,
        onProgress: ((ImportProgress) -> Unit)? = null,
    ): NodeConfigImportRuntime {
        val progressObserver = onProgress?.let { cb ->
            object : FfiConfigImportProgressObserver {
                override fun onProgress(step: RustConfigImportStep, current: UInt, total: UInt) {
                    cb(ImportProgress(step = step.toDomain(), current = current.toInt(), total = total.toInt()))
                }
            }
        }
        host.execOp(errorMapper = { it.toNodeConfigException() }) { rt, c ->
            rt.importNodeConfig(rawJson, sections.toFfi(), progressObserver, c)
        }
        val effectiveRadioId = host.connectionState.value.radioIdOrNull?.toMc1Uuid() ?: radioID
        val runtime = NodeConfigImportRuntime(this, effectiveRadioId, isCurrentRuntime)
        runtime.requireCurrent()
        return runtime
    }

    suspend fun previewImport(rawJson: String, sections: ConfigSections): ImportPreview {
        val overwrites = host.execOp(errorMapper = { it.toNodeConfigException() }) { rt, c ->
            rt.previewNodeConfigImport(rawJson, sections.toFfi(), c)
        }
        return ImportPreview(channelsOverwriteExisting = overwrites)
    }

    suspend fun loadDeviceStateForDiff(): NodeConfigDeviceDiff {
        val selfInfo = host.execOp { rt, c -> rt.refreshDeviceInfo(c) }.toDomainSelfInfo()
        return NodeConfigDeviceDiff(
            name = selfInfo.name,
            radio = buildRadioSettings(selfInfo),
            position = NodePositionSettings(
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
