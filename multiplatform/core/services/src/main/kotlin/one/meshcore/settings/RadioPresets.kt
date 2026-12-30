package one.meshcore.settings

import one.meshcore.backup.RegionSelection
import one.meshcore.backup.toRegionSelection
import one.meshcore.model.PresetLocation
import uniffi.mc1_app.RadioPresetEntry
import uniffi.mc1_app.RadioRegionFilter
import uniffi.mc1_ffi.isRadioPresetSelectable
import uniffi.mc1_ffi.matchingRadioPresetIds
import uniffi.mc1_ffi.nearestRepeatPresetId
import uniffi.mc1_ffi.radioPresetCatalog
import uniffi.mc1_ffi.radioPresetIdsForLocale
import uniffi.mc1_ffi.radioPresetIdsForRegion
import uniffi.mc1_ffi.recommendedRadioPresetId
import uniffi.mc1_ffi.reconcileRadioPresetId
import uniffi.mc1_ffi.resolveRadioPresetId
import uniffi.mc1_ffi.visibleRadioPresetIds
import uniffi.mc1_app.RadioRegion as RustRadioRegion

object RadioPresets {
    internal val catalog by lazy { radioPresetCatalog() }

    val all: List<RadioPreset> by lazy { catalog.presets.map { it.toDomain() } }

    val repeatPresets: List<RadioPreset> by lazy { catalog.repeatPresets.map { it.toDomain() } }

    private val byId: Map<String, RadioPreset> by lazy { all.associateBy { it.id } }

    private val repeatById: Map<String, RadioPreset> by lazy { repeatPresets.associateBy { it.id } }

    data class RadioPresetRf(
        val frequencyKHz: Long,
        val bandwidthHz: Long,
        val spreadingFactor: Int,
        val codingRate: Int,
    )

    fun selectablePresets(region: RegionSelection?, activePresetId: String?): List<RadioPreset> =
        presetsForLocale(region?.countryCode).filter {
            isSelectable(it, region) || it.id == activePresetId
        }

    fun matchingPresets(
        frequencyKHz: Long,
        bandwidthHz: Long,
        spreadingFactor: Int,
        codingRate: Int,
    ): List<RadioPreset> {
        val freq = frequencyKHz.toUIntOrNull() ?: return emptyList()
        val bw = bandwidthHz.toUIntOrNull() ?: return emptyList()
        val sf = spreadingFactor.toUByteOrNull() ?: return emptyList()
        val cr = codingRate.toUByteOrNull() ?: return emptyList()
        return matchingRadioPresetIds(freq, bw, sf, cr).mapNotNull { byId[it] }
    }

    fun resolvedPreset(rf: RadioPresetRf, preferredID: String? = null, region: RegionSelection? = null): RadioPreset? {
        val freq = rf.frequencyKHz.toUIntOrNull() ?: return null
        val bw = rf.bandwidthHz.toUIntOrNull() ?: return null
        val sf = rf.spreadingFactor.toUByteOrNull() ?: return null
        val cr = rf.codingRate.toUByteOrNull() ?: return null
        return resolveRadioPresetId(freq, bw, sf, cr, preferredID, region?.toFilter())?.let { byId[it] }
    }

    fun resolvedPreset(
        snapshot: RadioDeviceSnapshot,
        preferredID: String? = snapshot.appliedRadioPresetID,
        region: RegionSelection? = null,
    ): RadioPreset? = resolvedPreset(
        rf = RadioPresetRf(
            frequencyKHz = snapshot.frequencyKHz,
            bandwidthHz = snapshot.bandwidthHz,
            spreadingFactor = snapshot.spreadingFactor,
            codingRate = snapshot.codingRate,
        ),
        preferredID = preferredID,
        region = region,
    )

    fun retainedAppliedPresetID(rf: RadioPresetRf, preferredID: String?, clientRepeat: Boolean): String? {
        if (preferredID == null) return null
        if (clientRepeat) return preferredID
        val freq = rf.frequencyKHz.toUIntOrNull() ?: return null
        val bw = rf.bandwidthHz.toUIntOrNull() ?: return null
        val sf = rf.spreadingFactor.toUByteOrNull() ?: return null
        val cr = rf.codingRate.toUByteOrNull() ?: return null
        return reconcileRadioPresetId(preferredID, clientRepeat = false, freq, bw, sf, cr)
    }

    fun matchingPreset(frequencyKHz: Long, bandwidthHz: Long, spreadingFactor: Int, codingRate: Int): RadioPreset? =
        resolvedPreset(RadioPresetRf(frequencyKHz, bandwidthHz, spreadingFactor, codingRate))

    fun matchingPreset(snapshot: RadioDeviceSnapshot): RadioPreset? = matchingPreset(
        frequencyKHz = snapshot.frequencyKHz,
        bandwidthHz = snapshot.bandwidthHz,
        spreadingFactor = snapshot.spreadingFactor,
        codingRate = snapshot.codingRate,
    )

    fun matchingRepeatPreset(frequencyKHz: Long): RadioPreset? =
        repeatPresets.firstOrNull { it.frequencyKHz == frequencyKHz }

    fun matchingDisplayedPreset(snapshot: RadioDeviceSnapshot, region: RegionSelection? = null): RadioPreset? =
        if (snapshot.clientRepeat) {
            matchingRepeatPreset(snapshot.frequencyKHz)
        } else {
            resolvedPreset(snapshot, preferredID = snapshot.appliedRadioPresetID, region = region)
        }

    fun nearestRepeatPreset(toFrequencyKHz: Long): RadioPreset? =
        toFrequencyKHz.toUIntOrNull()?.let { nearestRepeatPresetId(it) }?.let { repeatById[it] }

    fun setRadioArgs(preset: RadioPreset): SetRadioArgs = SetRadioArgs(
        frequencyMHz = preset.frequencyMHz,
        bandwidthKHz = preset.bandwidthKHz,
        spreadingFactor = preset.spreadingFactor,
        codingRate = preset.codingRate,
    )

    fun presetsForLocale(countryCode: String? = null): List<RadioPreset> =
        radioPresetIdsForLocale(countryCode).mapNotNull { byId[it] }

    fun recommended(forLocation: PresetLocation): RadioPreset? = recommended(forLocation.toRegionSelection())

    fun recommended(forRegion: RegionSelection): RadioPreset? =
        recommendedRadioPresetId(forRegion.toFilter())?.let { byId[it] }

    fun presets(forLocation: PresetLocation): List<RadioPreset> = presets(forLocation.toRegionSelection())

    fun presets(forRegion: RegionSelection): List<RadioPreset> =
        radioPresetIdsForRegion(forRegion.toFilter()).mapNotNull { byId[it] }

    fun isSelectable(preset: RadioPreset, location: PresetLocation?): Boolean =
        isSelectable(preset, location?.toRegionSelection())

    fun isSelectable(preset: RadioPreset, region: RegionSelection?): Boolean =
        isRadioPresetSelectable(preset.id, region?.toFilter())

    fun visiblePresets(location: PresetLocation?, activePresetId: String?): List<RadioPreset> =
        visiblePresets(location?.toRegionSelection(), activePresetId)

    fun visiblePresets(region: RegionSelection?, activePresetId: String?): List<RadioPreset> =
        visibleRadioPresetIds(region?.toFilter(), activePresetId).mapNotNull { byId[it] }
}

private fun Long.toUIntOrNull(): UInt? = if (this in 0L..UInt.MAX_VALUE.toLong()) toUInt() else null

private fun Int.toUByteOrNull(): UByte? = if (this in 0..UByte.MAX_VALUE.toInt()) toUByte() else null

private fun RegionSelection.toFilter(): RadioRegionFilter = RadioRegionFilter(
    countryCode = countryCode,
    administrativeAreaCode = administrativeAreaCode,
    countyKey = countyKey,
)

private fun RustRadioRegion.toDomain(): RadioRegion = when (this) {
    RustRadioRegion.NORTH_AMERICA -> RadioRegion.NORTH_AMERICA
    RustRadioRegion.SOUTH_AMERICA -> RadioRegion.SOUTH_AMERICA
    RustRadioRegion.EUROPE -> RadioRegion.EUROPE
    RustRadioRegion.OCEANIA -> RadioRegion.OCEANIA
    RustRadioRegion.ASIA -> RadioRegion.ASIA
}

private fun RadioPresetEntry.toDomain(): RadioPreset = RadioPreset(
    id = id,
    name = name,
    region = region.toDomain(),
    frequencyMHz = frequencyKhz.toDouble() / KHZ_PER_MHZ_DOUBLE,
    bandwidthKHz = bandwidthHz.toDouble() / HZ_PER_KHZ_DOUBLE,
    spreadingFactor = spreadingFactor.toInt(),
    codingRate = codingRate.toInt(),
    repeatSectionHeader = repeatSectionHeader,
    pathHashSize = pathHashSize?.toInt(),
)

private const val KHZ_PER_MHZ_DOUBLE = 1000.0
private const val HZ_PER_KHZ_DOUBLE = 1000.0

enum class RadioRegion(val displayName: String) {
    NORTH_AMERICA("North America"),
    SOUTH_AMERICA("South America"),
    EUROPE("Europe"),
    OCEANIA("Oceania"),
    ASIA("Asia"),
    ;

    val shortCode: String
        get() = when (this) {
            NORTH_AMERICA -> "NA"
            SOUTH_AMERICA -> "SA"
            EUROPE -> "EU"
            OCEANIA -> "AU"
            ASIA -> "AS"
        }

    companion object {
        fun regionsForCountry(countryCode: String?): List<RadioRegion> =
            uniffi.mc1_ffi.regionsForCountry(countryCode).map { it.toDomain() }
    }
}
