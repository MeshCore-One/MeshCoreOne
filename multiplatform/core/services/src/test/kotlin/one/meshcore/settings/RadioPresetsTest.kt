package one.meshcore.settings

import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RadioPresetsTest {
    private data class ExpectedPresetSpec(
        val id: String,
        val freqMHz: Double? = null,
        val bwKHz: Double? = null,
        val sf: Int? = null,
        val cr: Int? = null,
        val hashSize: Int? = null,
        val hashMode: Int? = null,
        val name: String? = null,
        val region: RadioRegion? = null,
    )

    @Test
    fun presetCatalogParametersAndPathHashModesMatchShippedSpecs() {
        val specs = listOf(
            ExpectedPresetSpec(
                "us-ca",
                910.525,
                62.5,
                7,
                5,
                hashSize = null,
                hashMode = null,
                region = RadioRegion.NORTH_AMERICA,
            ),
            ExpectedPresetSpec(
                "phillymesh",
                919.500,
                500.0,
                10,
                5,
                hashSize = 2,
                hashMode = 1,
                name = "PhillyMesh",
                region = RadioRegion.NORTH_AMERICA,
            ),
            ExpectedPresetSpec(
                "lvmesh",
                910.525,
                500.0,
                10,
                5,
                hashSize = 2,
                hashMode = 1,
                name = "LVMesh",
                region = RadioRegion.NORTH_AMERICA,
            ),
            ExpectedPresetSpec("br", 923.125, 62.5, 8, 8, region = RadioRegion.SOUTH_AMERICA),
            ExpectedPresetSpec(
                "ca-bc",
                909.0,
                62.5,
                7,
                5,
                hashSize = null,
                name = "Canada: BC",
                region = RadioRegion.NORTH_AMERICA,
            ),
            ExpectedPresetSpec("au-narrow", 916.575, 62.5, 7, 7),
            ExpectedPresetSpec("cz-narrow", 869.432, 62.5, 7, 5, hashSize = 2, hashMode = 1),
            ExpectedPresetSpec("hu", hashSize = 2, hashMode = 1),
            ExpectedPresetSpec("ca", hashSize = 3, hashMode = 2),
            ExpectedPresetSpec(
                "nz-lr",
                hashSize = 1,
                hashMode = 0,
                name = "New Zealand (Gisborne)",
            ),
            ExpectedPresetSpec("wcmesh", hashSize = 3, hashMode = 2),
        )
        for (spec in specs) {
            val preset = RadioPresets.all.first { it.id == spec.id }
            spec.freqMHz?.let { assertEquals(it, preset.frequencyMHz, spec.id) }
            spec.bwKHz?.let { assertEquals(it, preset.bandwidthKHz, spec.id) }
            spec.sf?.let { assertEquals(it, preset.spreadingFactor, spec.id) }
            spec.cr?.let { assertEquals(it, preset.codingRate, spec.id) }
            spec.name?.let { assertEquals(it, preset.name, spec.id) }
            spec.region?.let { assertEquals(it, preset.region, spec.id) }
            if (spec.id in
                setOf("us-ca", "phillymesh", "lvmesh", "ca-bc", "cz-narrow", "hu", "ca", "nz-lr", "wcmesh")
            ) {
                assertEquals(spec.hashSize, preset.pathHashSize, spec.id)
                if (spec.hashMode != null || spec.id == "us-ca") {
                    assertEquals(spec.hashMode, preset.pathHashMode, spec.id)
                }
            }
        }
        val us = RadioPresets.all.first { it.id == "us-ca" }
        val args = RadioPresets.setRadioArgs(us)
        assertEquals(910.525, args.frequencyMHz)
        assertEquals(62.5, args.bandwidthKHz)
        assertEquals(7, args.spreadingFactor)
        assertEquals(5, args.codingRate)
    }

    @Test
    fun recommendationsAndRegionOrderingMatchCountriesAndLocalities() {
        val cases = listOf(
            RegionSelection(countryCode = "US", source = RegionSource.MANUAL) to "us-ca",
            RegionSelection(
                countryCode = "US",
                administrativeAreaCode = "US-CA",
                countyKey = "los angeles",
                source = RegionSource.LOCATION,
            ) to
                "wcmesh",
            RegionSelection(countryCode = "US", administrativeAreaCode = "US-PA", source = RegionSource.LOCATION) to
                "lvmesh",
            RegionSelection(countryCode = "US", administrativeAreaCode = "US-NJ", source = RegionSource.LOCATION) to
                "lvmesh",
            RegionSelection(countryCode = "US", administrativeAreaCode = "US-DE", source = RegionSource.LOCATION) to
                "phillymesh",
            RegionSelection(countryCode = "US", administrativeAreaCode = "US-MD", source = RegionSource.LOCATION) to
                "phillymesh",
            RegionSelection(countryCode = "DE", source = RegionSource.MANUAL) to "eu-narrow",
            RegionSelection(countryCode = "BR", source = RegionSource.LOCATION) to "br",
            RegionSelection(countryCode = "CA", source = RegionSource.MANUAL) to "ca",
            RegionSelection(countryCode = "CA", administrativeAreaCode = "CA-BC", source = RegionSource.LOCATION) to
                "ca-bc",
            RegionSelection(countryCode = "CA", administrativeAreaCode = "CA-ON", source = RegionSource.LOCATION) to
                "ca",
            RegionSelection(countryCode = "HU", source = RegionSource.MANUAL) to "hu",
            RegionSelection(countryCode = "SK", source = RegionSource.MANUAL) to "sk",
            RegionSelection(countryCode = "CR", source = RegionSource.MANUAL) to "cr",
        )
        for ((region, expectedId) in cases) {
            assertEquals(expectedId, RadioPresets.recommended(region)?.id, region.toString())
        }
        assertEquals(
            listOf(
                RadioRegion.SOUTH_AMERICA,
                RadioRegion.NORTH_AMERICA,
                RadioRegion.EUROPE,
                RadioRegion.OCEANIA,
                RadioRegion.ASIA,
            ),
            RadioRegion.regionsForCountry("BR"),
        )
        assertEquals(RadioRegion.NORTH_AMERICA, RadioPresets.presetsForLocale("US").first().region)
    }

    @Test
    fun matchingAndResolutionResolveAliasesAndPreferredIds() {
        val us = RadioPresets.all.first { it.id == "us-ca" }
        val br = RadioPresets.all.first { it.id == "br" }
        val ch = RadioPresets.all.first { it.id == "ch" }
        val philly = RadioPresets.all.first { it.id == "phillymesh" }

        assertEquals(listOf("us-ca", "ca"), matchingIds(us))
        assertEquals(listOf("au-sa-wa", "br"), matchingIds(br))
        assertEquals(listOf("eu-narrow", "ch", "nl-li"), matchingIds(ch))
        assertEquals(listOf("phillymesh"), matchingIds(philly))

        assertNull(RadioPresets.matchingPreset(us.frequencyKHz, us.bandwidthHz, us.spreadingFactor, us.codingRate))
        assertNull(RadioPresets.matchingPreset(us.frequencyKHz, us.bandwidthHz, us.spreadingFactor + 1, us.codingRate))

        assertEquals(
            "us-ca",
            RadioPresets.resolvedPreset(
                us.presetRf(),
                region = RegionSelection(countryCode = "US", source = RegionSource.MANUAL),
            )?.id,
        )
        assertEquals(
            "ca",
            RadioPresets.resolvedPreset(
                us.presetRf(),
                region = RegionSelection(countryCode = "CA", source = RegionSource.MANUAL),
            )?.id,
        )
        assertEquals("br", RadioPresets.resolvedPreset(br.presetRf(), preferredID = "br")?.id)
        assertEquals("au-sa-wa", RadioPresets.resolvedPreset(br.presetRf(), preferredID = "au-sa-wa")?.id)
        assertNull(RadioPresets.resolvedPreset(br.presetRf(), preferredID = "us-ca"))
        val auSa = RegionSelection(countryCode = "AU", administrativeAreaCode = "AU-SA", source = RegionSource.LOCATION)
        assertEquals("br", RadioPresets.resolvedPreset(br.presetRf(), preferredID = "br", region = auSa)?.id)

        assertEquals(
            "br",
            RadioPresets.retainedAppliedPresetID(br.presetRf(), preferredID = "br", clientRepeat = false),
        )
        assertNull(RadioPresets.retainedAppliedPresetID(us.presetRf(), preferredID = "br", clientRepeat = false))
        assertEquals("br", RadioPresets.retainedAppliedPresetID(us.presetRf(), preferredID = "br", clientRepeat = true))
    }

    @Test
    fun selectabilityAndVisibilityGateCountyAndRepeatPresets() {
        val byId = RadioPresets.all.associateBy { it.id }
        val usManual = RegionSelection(countryCode = "US", source = RegionSource.MANUAL)
        val usCaManual =
            RegionSelection(countryCode = "US", administrativeAreaCode = "US-CA", source = RegionSource.MANUAL)
        val usCaLoc =
            RegionSelection(countryCode = "US", administrativeAreaCode = "US-CA", source = RegionSource.LOCATION)
        val orange =
            RegionSelection(
                countryCode = "US",
                administrativeAreaCode = "US-CA",
                countyKey = "orange",
                source = RegionSource.LOCATION,
            )
        val la =
            RegionSelection(
                countryCode = "US",
                administrativeAreaCode = "US-CA",
                countyKey = "los angeles",
                source = RegionSource.LOCATION,
            )
        val pa = RegionSelection(countryCode = "US", administrativeAreaCode = "US-PA", source = RegionSource.LOCATION)
        val nj = RegionSelection(countryCode = "US", administrativeAreaCode = "US-NJ", source = RegionSource.LOCATION)
        val de = RegionSelection(countryCode = "US", administrativeAreaCode = "US-DE", source = RegionSource.LOCATION)
        val md = RegionSelection(countryCode = "US", administrativeAreaCode = "US-MD", source = RegionSource.LOCATION)
        val tx = RegionSelection(countryCode = "US", administrativeAreaCode = "US-TX", source = RegionSource.LOCATION)
        val caLoc = RegionSelection(countryCode = "CA", source = RegionSource.LOCATION)

        val selectCases = listOf(
            Triple("us-ca", null, true),
            Triple("wcmesh", null, false),
            Triple("wcmesh", usManual, false),
            Triple("wcmesh", orange, true),
            Triple("au-qld", null, false),
            Triple("ca-bc", null, false),
            Triple("phillymesh", null, false),
            Triple("lvmesh", null, false),
            Triple("phillymesh", usManual, false),
            Triple("lvmesh", usManual, false),
            Triple("phillymesh", la, false),
            Triple("lvmesh", la, false),
            Triple("phillymesh", pa, true),
            Triple("lvmesh", pa, true),
            Triple("phillymesh", nj, true),
            Triple("lvmesh", nj, true),
            Triple("phillymesh", de, true),
            Triple("lvmesh", de, false),
            Triple("phillymesh", md, true),
            Triple("lvmesh", md, false),
        )
        for ((id, region, expected) in selectCases) {
            assertEquals(expected, RadioPresets.isSelectable(byId.getValue(id), region), "$id @ $region")
        }

        assertTrue(
            RadioPresets.presets(RegionSelection(countryCode = "BR", source = RegionSource.LOCATION)).any {
                it.id ==
                    "br"
            },
        )
        val caIds = RadioPresets.presets(caLoc).map { it.id }
        assertTrue(listOf("ca", "ca-bc").all { it in caIds })
        assertFalse(listOf("us-ca", "phillymesh", "lvmesh").any { it in caIds })

        val calVisible = RadioPresets.visiblePresets(usCaLoc, activePresetId = null).map { it.id }
        assertTrue("us-ca" in calVisible && "eu-narrow" !in calVisible)
        val travelerVisible = RadioPresets.visiblePresets(usCaLoc, activePresetId = "eu-narrow").map { it.id }
        assertTrue("us-ca" in travelerVisible && "eu-narrow" in travelerVisible)
        assertFalse(RadioPresets.presets(usCaLoc).any { it.id == "eu-narrow" })

        val laVisible = RadioPresets.visiblePresets(la, activePresetId = null).map { it.id }
        assertTrue("wcmesh" in laVisible && "us-ca" in laVisible)
        val caManualVisible = RadioPresets.visiblePresets(usCaManual, activePresetId = null).map { it.id }
        assertTrue("wcmesh" !in caManualVisible && "us-ca" in caManualVisible)

        val localeVisible = RadioPresets.visiblePresets(region = null, activePresetId = null).map { it.id }
        assertTrue(listOf("us-ca", "eu-narrow").all { it in localeVisible })
        assertFalse(listOf("wcmesh", "phillymesh", "lvmesh", "au-qld").any { it in localeVisible })
        val bermuda = RegionSelection(countryCode = "BM", source = RegionSource.MANUAL)
        assertEquals(
            localeVisible.toSet(),
            RadioPresets.visiblePresets(bermuda, activePresetId = null).map {
                it.id
            }.toSet(),
        )

        assertFalse(RadioPresets.selectablePresets(region = null, activePresetId = null).any { it.id == "wcmesh" })
        assertTrue(RadioPresets.selectablePresets(region = null, activePresetId = "wcmesh").any { it.id == "wcmesh" })
        assertTrue(RadioPresets.selectablePresets(region = orange, activePresetId = null).any { it.id == "wcmesh" })

        val txPresets = RadioPresets.presets(tx).map { it.id }
        assertTrue(listOf("phillymesh", "lvmesh", "us-ca").all { it in txPresets })
        assertFalse(
            listOf("phillymesh", "lvmesh").any {
                it in RadioPresets.visiblePresets(tx, null).map { p -> p.id }
            },
        )
        assertTrue(listOf("phillymesh", "lvmesh").all { it in RadioPresets.visiblePresets(pa, null).map { p -> p.id } })

        assertEquals("repeat-918", assertNotNull(RadioPresets.nearestRepeatPreset(910_000)).id)
        val repeat = RadioPresets.repeatPresets.first { it.id == "repeat-918" }
        assertEquals(
            "repeat-918",
            RadioPresets.matchingDisplayedPreset(
                RadioDeviceSnapshot(repeat.frequencyKHz, 62_500, 7, 5, clientRepeat = true),
            )?.id,
        )
        val us = byId.getValue("us-ca")
        val usSnap =
            RadioDeviceSnapshot(
                us.frequencyKHz,
                us.bandwidthHz,
                us.spreadingFactor,
                us.codingRate,
                clientRepeat = false,
            )
        assertNull(RadioPresets.matchingDisplayedPreset(usSnap)?.id)
        assertEquals(
            "us-ca",
            RadioPresets.matchingDisplayedPreset(
                usSnap,
                RegionSelection(countryCode = "US", source = RegionSource.MANUAL),
            )?.id,
        )
        assertEquals(
            "ca",
            RadioPresets.matchingDisplayedPreset(
                usSnap,
                RegionSelection(countryCode = "CA", source = RegionSource.MANUAL),
            )?.id,
        )
        assertEquals(
            "us-ca",
            RadioPresets.matchingDisplayedPreset(
                usSnap.copy(appliedRadioPresetID = "us-ca"),
                RegionSelection(countryCode = "CA", source = RegionSource.MANUAL),
            )?.id,
        )
        assertFalse(RadioDeviceSnapshot(910_525, 62_500, 7, 5, firmwareVersion = 10).supportsDefaultFloodScope)
        assertTrue(RadioDeviceSnapshot(910_525, 62_500, 7, 5, firmwareVersion = 11).supportsDefaultFloodScope)
    }

    private fun matchingIds(preset: RadioPreset): List<String> = RadioPresets.matchingPresets(
        frequencyKHz = preset.frequencyKHz,
        bandwidthHz = preset.bandwidthHz,
        spreadingFactor = preset.spreadingFactor,
        codingRate = preset.codingRate,
    ).map { it.id }

    private fun RadioPreset.presetRf(): RadioPresets.RadioPresetRf = RadioPresets.RadioPresetRf(
        frequencyKHz = frequencyKHz,
        bandwidthHz = bandwidthHz,
        spreadingFactor = spreadingFactor,
        codingRate = codingRate,
    )
}
