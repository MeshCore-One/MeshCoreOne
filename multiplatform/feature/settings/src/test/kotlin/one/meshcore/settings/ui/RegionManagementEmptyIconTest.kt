package one.meshcore.settings.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class RegionManagementEmptyIconTest {
    @Test
    fun filterKeepsMatchingNamesIgnoreCase() {
        val regions = listOf("Bay Area", "EU", "Private")
        assertEquals(listOf("Bay Area"), filteredKnownRegions(regions, "bay"))
        assertEquals(regions, filteredKnownRegions(regions, "  "))
    }

    @Test
    fun filterMatchesAnAccentedRegionWithoutTheAccent() {
        val regions = listOf("São Paulo", "Bay Area")
        assertEquals(listOf("São Paulo"), filteredKnownRegions(regions, "sao"))
        assertEquals(emptyList(), filteredKnownRegions(regions, "munich"))
    }

    @Test
    fun pickerMatchesAnAccentedNameWithoutTheAccent() {
        val options = listOf("BR-SP" to "São Paulo", "US-CA" to "California")
        assertEquals(listOf("BR-SP" to "São Paulo"), filteredRegionPickerOptions(options, "sao"))
        assertEquals(options, filteredRegionPickerOptions(options, ""))
        assertEquals(emptyList(), filteredRegionPickerOptions(options, "munich"))
    }

    @Test
    fun aPersistedRegionImmediatelyAppearsInTheDisplayedList() {
        assertEquals(
            listOf("Bay Area", "EU"),
            regionManagementRegionsAfterAdd(listOf("EU"), "Bay Area"),
        )
        assertEquals(
            listOf("EU"),
            regionManagementRegionsAfterAdd(listOf("EU"), "EU"),
        )
    }

    @Test
    fun aRemovedRegionImmediatelyLeavesTheDisplayedList() {
        assertEquals(
            listOf("EU"),
            regionManagementRegionsAfterRemove(listOf("Bay Area", "EU"), "Bay Area"),
        )
    }
}
