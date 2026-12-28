package one.meshcore.map

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import one.meshcore.settings.RadioRegion
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

class RegionalAreasTest {
    @Test
    fun showsSubdivisionPickerIsTrueForUsAndAuFalseForPtAndNil() {
        assertTrue(RegionalAreas.showsSubdivisionPicker("US"))
        assertTrue(RegionalAreas.showsSubdivisionPicker("AU"))
        assertFalse(RegionalAreas.showsSubdivisionPicker("PT"))
        assertTrue(RegionalAreas.showsSubdivisionPicker("CA"))
        assertFalse(RegionalAreas.showsSubdivisionPicker(null))
    }

    @Test
    fun matchSubdivisionResolvesLongFormAndShortCode() {
        assertEquals("US-CA", RegionalAreas.matchSubdivision(country = "US", normalized = "california"))
        assertEquals("US-CA", RegionalAreas.matchSubdivision(country = "US", normalized = "ca"))
        assertEquals("AU-QLD", RegionalAreas.matchSubdivision(country = "AU", normalized = "queensland"))
        assertEquals("AU-QLD", RegionalAreas.matchSubdivision(country = "AU", normalized = "qld"))
        assertEquals("AU-SA", RegionalAreas.matchSubdivision(country = "AU", normalized = "south australia"))
        assertEquals("AU-WA", RegionalAreas.matchSubdivision(country = "AU", normalized = "wa"))
        assertEquals("US-PA", RegionalAreas.matchSubdivision(country = "US", normalized = "pennsylvania"))
        assertEquals("US-PA", RegionalAreas.matchSubdivision(country = "US", normalized = "pa"))
        assertEquals("US-NJ", RegionalAreas.matchSubdivision(country = "US", normalized = "new jersey"))
        assertEquals("US-DE", RegionalAreas.matchSubdivision(country = "US", normalized = "delaware"))
        assertEquals("US-MD", RegionalAreas.matchSubdivision(country = "US", normalized = "maryland"))
    }

    @Test
    fun matchSubdivisionMissesUnknownNamesAndCountries() {
        assertNull(RegionalAreas.matchSubdivision(country = "US", normalized = "pr"))
        assertNull(RegionalAreas.matchSubdivision(country = "DE", normalized = "bavaria"))
        assertNull(RegionalAreas.matchSubdivision(country = "US", normalized = null))
        assertNull(RegionalAreas.matchSubdivision(country = "XX", normalized = "california"))
    }

    @Test
    fun usSubdivisionsListsAllFiftyStatesAndDc() {
        val ids = RegionalAreas.subdivisions("US").map { it.id }.toSet()
        assertEquals(51, ids.size)
        assertTrue("US-CA" in ids)
        assertTrue("US-TX" in ids)
        assertTrue("US-DC" in ids)
        assertTrue("US-HI" in ids)
    }

    @Test
    fun auSubdivisionsListsAllStatesAndTerritories() {
        assertEquals(
            setOf(
                "AU-ACT",
                "AU-NSW",
                "AU-NT",
                "AU-QLD",
                "AU-SA",
                "AU-TAS",
                "AU-VIC",
                "AU-WA",
            ),
            RegionalAreas.subdivisions("AU").map { it.id }.toSet(),
        )
    }

    @Test
    fun caSubdivisionsListsEveryProvinceAndTerritory() {
        assertEquals(
            setOf(
                "CA-AB",
                "CA-BC",
                "CA-MB",
                "CA-NB",
                "CA-NL",
                "CA-NS",
                "CA-NT",
                "CA-NU",
                "CA-ON",
                "CA-PE",
                "CA-QC",
                "CA-SK",
                "CA-YT",
            ),
            RegionalAreas.subdivisions("CA").map { it.id }.toSet(),
        )
    }

    @Test
    fun matchSubdivisionAcceptsCommonCanadaGeocoderAliases() {
        assertEquals("CA-PE", RegionalAreas.matchSubdivision(country = "CA", normalized = "pei"))
        assertEquals("CA-NT", RegionalAreas.matchSubdivision(country = "CA", normalized = "nwt"))
        assertEquals("CA-NL", RegionalAreas.matchSubdivision(country = "CA", normalized = "newfoundland"))
        assertEquals("CA-YT", RegionalAreas.matchSubdivision(country = "CA", normalized = "yukon territory"))
        assertEquals("CA-BC", RegionalAreas.matchSubdivision(country = "CA", normalized = "british columbia"))
        assertEquals("CA-BC", RegionalAreas.matchSubdivision(country = "CA", normalized = "bc"))
    }

    @Test
    fun displayNameUsesShortFormForBritishColumbia() {
        val region = RegionSelection(
            countryCode = "CA",
            administrativeAreaCode = "CA-BC",
            source = RegionSource.MANUAL,
        )
        assertEquals("British Columbia", RegionalAreas.displayName(region, inLocale = EN))
    }

    @Test
    fun administrativeAreaKindIsStateExceptCanada() {
        assertEquals(RegionalAreas.AdministrativeAreaKind.STATE, RegionalAreas.administrativeAreaKind("US"))
        assertEquals(RegionalAreas.AdministrativeAreaKind.STATE, RegionalAreas.administrativeAreaKind("AU"))
        assertEquals(RegionalAreas.AdministrativeAreaKind.PROVINCE, RegionalAreas.administrativeAreaKind("CA"))
        assertEquals(RegionalAreas.AdministrativeAreaKind.STATE, RegionalAreas.administrativeAreaKind("PT"))
    }

    @Test
    fun matchSubdivisionFindsTexasAndVictoriaAndDcExtras() {
        assertEquals("US-TX", RegionalAreas.matchSubdivision(country = "US", normalized = "texas"))
        assertEquals("US-TX", RegionalAreas.matchSubdivision(country = "US", normalized = "tx"))
        assertEquals("AU-VIC", RegionalAreas.matchSubdivision(country = "AU", normalized = "victoria"))
        assertEquals("AU-NSW", RegionalAreas.matchSubdivision(country = "AU", normalized = "nsw"))
        assertEquals("US-DC", RegionalAreas.matchSubdivision(country = "US", normalized = "washington dc"))
        assertEquals("US-DC", RegionalAreas.matchSubdivision(country = "US", normalized = "washington d.c."))
    }

    @Test
    fun displayNameShowsTexasAlone() {
        val selection = RegionSelection(
            countryCode = "US",
            administrativeAreaCode = "US-TX",
            source = RegionSource.MANUAL,
        )
        assertEquals("Texas", RegionalAreas.displayName(selection, inLocale = EN))
    }

    @Test
    fun countryCatalogEntriesResolveRadioRegions() {
        val ids = RegionalAreas.countries.map { it.id }
        assertTrue(ids.isNotEmpty())
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(RadioRegion.NORTH_AMERICA, RadioRegion.regionsForCountry("US").first())
        assertEquals(RadioRegion.OCEANIA, RadioRegion.regionsForCountry("AU").first())
        assertEquals(RadioRegion.EUROPE, RadioRegion.regionsForCountry("DE").first())
        assertEquals(RadioRegion.ASIA, RadioRegion.regionsForCountry("VN").first())
    }

    @Test
    fun regionResolverResolvesIdahoUnderTurkishLocale() = runTest {
        val previousLocale = Locale.getDefault()
        val turkish = Locale.forLanguageTag("tr-TR")
        try {
            Locale.setDefault(turkish)
            assertNull(RegionalAreas.matchSubdivision(country = "US", normalized = "IDAHO".lowercase(turkish)))
            val location = object : LocationService {
                override val authorizationStatus = MutableStateFlow(LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE)
                override val currentLocation = MutableStateFlow<LatLng?>(null)
                override val currentAltitudeMeters = MutableStateFlow<Double?>(null)
                override val isRequestingLocation = MutableStateFlow(false)
                override fun requestPermissionIfNeeded() = Unit
                override fun requestLocation() = Unit
                override suspend fun requestCurrentLocation(timeout: Duration): LatLng = LatLng(43.615, -116.2023)
            }
            val geocoder = object : Geocoder {
                override suspend fun reverseGeocode(location: LatLng, preferredLocale: String?): GeocodeResult =
                    GeocodeResult(countryCode = "US", administrativeArea = "IDAHO", subAdministrativeArea = null)

                override fun cancelGeocode() = Unit
            }
            val selection = RegionResolver(location, geocoder, RegionalAreas).resolve()
            assertEquals("US", selection?.countryCode)
            assertEquals("US-ID", selection?.administrativeAreaCode)
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun matchCountyResolvesCatalogedCaliforniaCounties() {
        assertEquals(
            "los angeles",
            RegionalAreas.matchCounty(country = "US", state = "US-CA", normalized = "los angeles"),
        )
        assertEquals(
            "san luis obispo",
            RegionalAreas.matchCounty(country = "US", state = "US-CA", normalized = "san luis obispo"),
        )
    }

    @Test
    fun matchCountyIsUsOnlyAndMissesUnknownInputs() {
        assertNull(RegionalAreas.matchCounty(country = "AU", state = "AU-QLD", normalized = "los angeles"))
        assertNull(RegionalAreas.matchCounty(country = "US", state = "US-TX", normalized = "los angeles"))
        assertNull(RegionalAreas.matchCounty(country = "US", state = "US-CA", normalized = "sacramento"))
        assertNull(RegionalAreas.matchCounty(country = "US", state = null, normalized = "los angeles"))
        assertNull(RegionalAreas.matchCounty(country = "US", state = "US-CA", normalized = null))
    }

    @Test
    fun displayNameShowsStateAloneForUsAndCanada() {
        val selection = RegionSelection(
            countryCode = "US",
            administrativeAreaCode = "US-CA",
            source = RegionSource.LOCATION,
        )
        assertEquals("California", RegionalAreas.displayName(selection, inLocale = EN))
    }

    @Test
    fun displayNameCombinesStateAndCountryElsewhere() {
        val selection = RegionSelection(
            countryCode = "AU",
            administrativeAreaCode = "AU-QLD",
            source = RegionSource.MANUAL,
        )
        assertEquals("Queensland, Australia", RegionalAreas.displayName(selection, inLocale = EN))
    }

    @Test
    fun displayNameFallsBackToCountryThenRawCodes() {
        val countryOnly = RegionSelection(countryCode = "NZ", source = RegionSource.MANUAL)
        assertEquals("New Zealand", RegionalAreas.displayName(countryOnly, inLocale = EN))

        val unknown = RegionSelection(
            countryCode = "XX",
            administrativeAreaCode = "XX-YY",
            source = RegionSource.MANUAL,
        )
        assertEquals("XX-YY, XX", RegionalAreas.displayName(unknown, inLocale = EN))
    }

    @Test
    fun countryDisplayNameFollowsTheRequestedLocale() {
        assertEquals("Germany", RegionalAreas.countryDisplayName("DE", EN))
        assertEquals("Deutschland", RegionalAreas.countryDisplayName("DE", "de"))
    }

    @Test
    fun countriesSortedByLocalizedNameOrdersEnglishNames() {
        val ids = RegionalAreas.countriesSortedByLocalizedName(EN).map { it.id }
        assertEquals("AU", ids.first())
        assertEquals("VN", ids.last())
    }

    @Test
    fun displayNamePrefersLocalizedSubdivisionOverEnglishFallback() {
        val selection = RegionSelection(
            countryCode = "US",
            administrativeAreaCode = "US-CA",
            source = RegionSource.LOCATION,
        )
        assertEquals(
            "Kalifornien",
            RegionalAreas.displayName(selection, inLocale = "de", subdivisionNames = mapOf("US-CA" to "Kalifornien")),
        )
    }

    private companion object {
        const val EN = "en"
    }
}
