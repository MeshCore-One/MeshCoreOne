package one.meshcore.settings

import one.meshcore.contact.AutoAddConfigBits
import one.meshcore.contact.AutoAddMode
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.rust.toException
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.mc1_ffi.validateRadioParams
import kotlin.math.roundToLong

suspend fun SettingsService.applyRadioPreset(preset: RadioPreset) {
    host.execRadioWrite(FfiRadioWrite.ApplyRadioPreset(presetId = preset.id))
}

suspend fun SettingsService.applyManualRadioParams(params: ManualRadioParams) {
    writeManualRadioParams(params)
}

suspend fun SettingsService.setFrequencyVerified(frequencyMHz: Double) {
    host.execRadioWrite(
        FfiRadioWrite.SetRadioParams(
            frequencyKhz = (frequencyMHz * SettingsService.KHZ_PER_MHZ).roundToLong().toUInt(),
            bandwidthHz = null,
            spreadingFactor = null,
            codingRate = null,
            clientRepeat = null,
            appliedRadioPresetId = null,
            preserveLiveRepeat = false,
        ),
    )
}

private suspend fun SettingsService.requireDeviceRow() = deviceRow()
    ?: throw SettingsServiceError.SessionError(MeshBridgeException(BridgeErrorCode.NOT_CONNECTED, "No device row"))

suspend fun SettingsService.enableClientRepeat() {
    val existing = requireDeviceRow()
    val preset = RadioPresets.nearestRepeatPreset(toFrequencyKHz = existing.frequency)
        ?: throw SettingsServiceError.InvalidResponse()
    writeRepeatPreset(preset.frequencyKHz)
}

suspend fun SettingsService.enableClientRepeat(repeatPresetFrequencyKHz: Long) =
    applyRepeatPreset(repeatPresetFrequencyKHz)

suspend fun SettingsService.applyRepeatFrequency(repeatPresetFrequencyKHz: Long) =
    applyRepeatPreset(repeatPresetFrequencyKHz)

private suspend fun SettingsService.applyRepeatPreset(repeatPresetFrequencyKHz: Long) {
    writeRepeatPreset(repeatPresetFrequencyKHz)
}

private suspend fun SettingsService.writeRepeatPreset(repeatPresetFrequencyKHz: Long) {
    val existing = requireDeviceRow()
    writeManualRadioParams(
        ManualRadioParams(
            frequencyMHz = repeatPresetFrequencyKHz / SettingsService.KHZ_PER_MHZ,
            bandwidthKHz = existing.bandwidth / SettingsService.HZ_PER_KHZ,
            spreadingFactor = existing.spreadingFactor,
            codingRate = existing.codingRate,
            txPower = null,
            clientRepeat = true,
        ),
    )
}

suspend fun SettingsService.disableClientRepeat() {
    val existing = requireDeviceRow()
    val restoredFrequency = existing.preRepeatFrequency ?: existing.frequency
    writeManualRadioParams(
        ManualRadioParams(
            frequencyMHz = restoredFrequency / SettingsService.KHZ_PER_MHZ,
            bandwidthKHz = (existing.preRepeatBandwidth ?: existing.bandwidth) / SettingsService.HZ_PER_KHZ,
            spreadingFactor = existing.preRepeatSpreadingFactor ?: existing.spreadingFactor,
            codingRate = existing.preRepeatCodingRate ?: existing.codingRate,
            txPower = null,
            clientRepeat = false,
        ),
    )
}

internal suspend fun SettingsService.writeManualRadioParams(params: ManualRadioParams) {
    val clientRepeat = params.clientRepeat
    host.execRadioWrite(
        FfiRadioWrite.SetRadioParams(
            frequencyKhz = (params.frequencyMHz * SettingsService.KHZ_PER_MHZ).roundToLong().toUInt(),
            bandwidthHz = (params.bandwidthKHz * SettingsService.HZ_PER_KHZ).roundToLong().toUInt(),
            spreadingFactor = params.spreadingFactor.toUByte(),
            codingRate = params.codingRate.toUByte(),
            clientRepeat = clientRepeat,
            appliedRadioPresetId = null,
            preserveLiveRepeat = clientRepeat == null,
        ),
    )
    if (params.txPower != null) writeVerifiedTxPower(params.txPower)
}

suspend fun SettingsService.setTxPowerVerified(power: Int) {
    writeVerifiedTxPower(power)
}

internal suspend fun SettingsService.writeVerifiedTxPower(power: Int) {
    host.execRadioWrite(FfiRadioWrite.SetTxPower(power.toByte()))
}

suspend fun SettingsService.refreshDeviceSettings() {
    try {
        host.runAsyncOp { rt, c -> rt.refreshDeviceInfo(c) }
    } catch (error: FfiException) {
        logger?.warning("refreshDeviceSettings failed: ${error.toException().message}")
    }
}

data class ManualRadioParams(
    val frequencyMHz: Double,
    val bandwidthKHz: Double,
    val spreadingFactor: Int,
    val codingRate: Int,
    val txPower: Int?,
    val clientRepeat: Boolean? = null,
)

sealed class ManualRadioParseResult {
    data class Ok(val params: ManualRadioParams) : ManualRadioParseResult()
    data object Invalid : ManualRadioParseResult()
}

fun parseManualRadioParams(
    texts: ManualRadioFormTexts,
    maxTxPower: Int = RadioDeviceSnapshot.DEFAULT_MAX_TX_POWER,
    clientRepeat: Boolean? = null,
): ManualRadioParseResult {
    val params = acceptedManualRadioParams(texts, maxTxPower, clientRepeat)
    return if (params == null) {
        ManualRadioParseResult.Invalid
    } else {
        ManualRadioParseResult.Ok(params)
    }
}

private fun acceptedManualRadioParams(
    texts: ManualRadioFormTexts,
    maxTxPower: Int,
    clientRepeat: Boolean?,
): ManualRadioParams? {
    val frequencyMHz = texts.frequencyMHz.trim().toDoubleOrNull() ?: return null
    val bandwidthKHz = texts.bandwidthKHz.trim().toDoubleOrNull() ?: return null
    val spreadingFactor = texts.spreadingFactor.trim().toIntOrNull() ?: return null
    val codingRate = texts.codingRate.trim().toIntOrNull() ?: return null
    val txPower = texts.txPower.trim().toIntOrNull() ?: return null
    if (!frequencyMHz.isFinite() || !bandwidthKHz.isFinite()) return null
    if (!RadioOptions.isStandardBandwidthKHz(bandwidthKHz)) return null
    val freqKhzLong = (frequencyMHz * KHZ_PER_MHZ).roundToLong()
    val bwHzLong = (bandwidthKHz * HZ_PER_KHZ).roundToLong()
    val validRanges = freqKhzLong in 0L..UInt.MAX_VALUE.toLong() &&
        bwHzLong in 0L..UInt.MAX_VALUE.toLong() &&
        spreadingFactor in 0..UByte.MAX_VALUE.toInt() &&
        codingRate in 0..UByte.MAX_VALUE.toInt() &&
        txPower in Byte.MIN_VALUE..Byte.MAX_VALUE &&
        maxTxPower in Byte.MIN_VALUE..Byte.MAX_VALUE
    if (!validRanges) return null
    val rustValid = try {
        validateRadioParams(
            frequencyKhz = freqKhzLong.toUInt(),
            bandwidthHz = bwHzLong.toUInt(),
            spreadingFactor = spreadingFactor.toUByte(),
            codingRate = codingRate.toUByte(),
            txPower = txPower.toByte(),
            maxTxPower = maxTxPower.toByte(),
        )
        true
    } catch (_: FfiException) {
        false
    }
    return if (rustValid) {
        ManualRadioParams(
            frequencyMHz = frequencyMHz,
            bandwidthKHz = bandwidthKHz,
            spreadingFactor = spreadingFactor,
            codingRate = codingRate,
            txPower = txPower,
            clientRepeat = clientRepeat,
        )
    } else {
        null
    }
}

fun RadioDeviceSnapshot.toFormTexts(): ManualRadioFormTexts = ManualRadioFormTexts(
    frequencyMHz = (frequencyKHz / KHZ_PER_MHZ).toString(),
    bandwidthKHz = RadioOptions.nearestBandwidthHz(bandwidthHz).let { (it / HZ_PER_KHZ).toString() },
    spreadingFactor = spreadingFactor.toString(),
    codingRate = codingRate.toString(),
    txPower = txPower?.toString().orEmpty(),
)

data class ManualRadioFormTexts(
    val frequencyMHz: String,
    val bandwidthKHz: String,
    val spreadingFactor: String,
    val codingRate: String,
    val txPower: String,
)

fun advancedRadioSettingsModified(
    current: ManualRadioFormTexts,
    seeded: ManualRadioFormTexts,
    clientRepeat: Boolean,
    snapshotClientRepeat: Boolean,
    supportsClientRepeat: Boolean,
): Boolean = current != seeded || (supportsClientRepeat && clientRepeat != snapshotClientRepeat)

fun advancedSettingsCanApply(
    isDeviceConnected: Boolean,
    settingsModified: Boolean,
    isApplying: Boolean,
    showSuccess: Boolean,
): Boolean = isDeviceConnected && settingsModified && !isApplying && !showSuccess

fun RadioDeviceSnapshot.preRepeatFrequencyMHz(): Double = (preRepeatFrequencyKHz ?: frequencyKHz) / KHZ_PER_MHZ

private const val KHZ_PER_MHZ = 1000.0
private const val HZ_PER_KHZ = 1000.0

data class NodesAutoAddSnapshot(
    val manualAddContacts: Boolean,
    val autoAddConfig: Int,
    val autoAddMaxHops: Int,
    val firmwareVersionString: String,
    val firmwareVersion: Int = 0,
) {
    val mode: AutoAddMode
        get() = AutoAddMode.mode(manualAddContacts = manualAddContacts, autoAddConfig = autoAddConfig)

    val supportsAutoAddConfig: Boolean
        get() = supportsAutoAddConfig(firmwareVersion, firmwareVersionString)

    val supportsAutoAddMaxHops: Boolean
        get() = supportsAutoAddMaxHops(firmwareVersion, firmwareVersionString)

    val autoAddContacts: Boolean
        get() = autoAddConfig and AutoAddConfigBits.CONTACTS != 0

    val autoAddRepeaters: Boolean
        get() = autoAddConfig and AutoAddConfigBits.REPEATERS != 0

    val autoAddRoomServers: Boolean
        get() = autoAddConfig and AutoAddConfigBits.ROOM_SERVERS != 0

    val autoAddSensors: Boolean
        get() = autoAddConfig and AutoAddConfigBits.SENSORS != 0

    val overwriteOldest: Boolean
        get() = autoAddConfig and AutoAddConfigBits.OVERWRITE_OLDEST != 0

    companion object {
        private const val AUTO_ADD_CONFIG_MIN_FIRMWARE_VERSION = 9
        private const val AUTO_ADD_CONFIG_MAJOR = 1
        private const val AUTO_ADD_CONFIG_MINOR = 12
        private const val AUTO_ADD_MAX_HOPS_MIN_FIRMWARE_VERSION = 10
        private const val AUTO_ADD_MAX_HOPS_MAJOR = 1
        private const val AUTO_ADD_MAX_HOPS_MINOR = 14

        fun supportsAutoAddConfig(firmwareVersion: Int, firmwareVersionString: String): Boolean =
            firmwareVersion >= AUTO_ADD_CONFIG_MIN_FIRMWARE_VERSION ||
                FirmwareVersion.isAtLeast(
                    firmwareVersionString,
                    major = AUTO_ADD_CONFIG_MAJOR,
                    minor = AUTO_ADD_CONFIG_MINOR,
                )

        fun supportsAutoAddMaxHops(firmwareVersion: Int, firmwareVersionString: String): Boolean =
            firmwareVersion >= AUTO_ADD_MAX_HOPS_MIN_FIRMWARE_VERSION ||
                FirmwareVersion.isAtLeast(
                    firmwareVersionString,
                    major = AUTO_ADD_MAX_HOPS_MAJOR,
                    minor = AUTO_ADD_MAX_HOPS_MINOR,
                )
    }
}

data class NodesAutoAddDraft(
    val mode: AutoAddMode,
    val autoAddContacts: Boolean = false,
    val autoAddRepeaters: Boolean = false,
    val autoAddRoomServers: Boolean = false,
    val autoAddSensors: Boolean = false,
    val overwriteOldest: Boolean = false,
    val autoAddMaxHops: Int = 0,
)

fun NodesAutoAddDraft.toAutoAddConfigBitmask(): Int {
    var config = 0
    if (overwriteOldest) config = config or AutoAddConfigBits.OVERWRITE_OLDEST
    if (mode == AutoAddMode.SELECTED_TYPES) {
        if (autoAddContacts) config = config or AutoAddConfigBits.CONTACTS
        if (autoAddRepeaters) config = config or AutoAddConfigBits.REPEATERS
        if (autoAddRoomServers) config = config or AutoAddConfigBits.ROOM_SERVERS
        if (autoAddSensors) config = config or AutoAddConfigBits.SENSORS
    }
    return config
}

fun NodesAutoAddDraft.manualAddContactsForWire(): Boolean = mode != AutoAddMode.ALL

fun NodesAutoAddSnapshot.settingsModified(draft: NodesAutoAddDraft): Boolean = draft != toDraft()

fun NodesAutoAddSnapshot.toDraft(): NodesAutoAddDraft = if (supportsAutoAddConfig) {
    NodesAutoAddDraft(
        mode = mode,
        autoAddContacts = autoAddContacts,
        autoAddRepeaters = autoAddRepeaters,
        autoAddRoomServers = autoAddRoomServers,
        autoAddSensors = autoAddSensors,
        overwriteOldest = overwriteOldest,
        autoAddMaxHops = autoAddMaxHops,
    )
} else {
    NodesAutoAddDraft(
        mode = if (manualAddContacts) AutoAddMode.MANUAL else AutoAddMode.ALL,
    )
}
