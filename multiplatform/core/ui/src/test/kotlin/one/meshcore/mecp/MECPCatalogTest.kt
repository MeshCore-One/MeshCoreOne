package one.meshcore.mecp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MECPCatalogTest {
    private val canonical = "MECP/0/M01 M02 T04 3pax 48.8566,2.3522 @1430 @en"
    private val englishReading = listOf(
        "MAYDAY",
        "Injury",
        "Unconscious person",
        "Flooding",
        "3 people",
        "14:30",
        "48.8566,2.3522 @en",
    ).joinToString("\n")

    @Test
    fun theCanonicalReadingJoinsSeverityPhrasesCountClockAndTail() {
        val reading = requireNotNull(MECPCatalog.reading(canonical, "en"))
        assertEquals(englishReading, reading)
        val display = MECPCatalog.displayText(canonical, "en")
        assertEquals(englishReading.replace("\n", " "), display)
        assertFalse(display.contains("3pax"))
        assertFalse(display.contains("@1430"))
        assertFalse(display.contains("Person count"))
    }

    @Test
    fun onePersonUsesTheSingularQuantityLine() {
        val display = MECPCatalog.displayText("MECP/3/M01 1pax", "en")
        assertTrue(display.contains("1 person"))
        assertFalse(display.contains("1 people"))
    }

    @Test
    fun anR03WithoutADurationKeepsTheSlot() {
        assertTrue(display("MECP/1/R03 near", "en").contains("[time]"))
    }

    @Test
    fun aTimestampShowsAsSentWithNoTimeZone() {
        val text = display("MECP/2/T01 @630", "en")
        assertTrue(text.endsWith("06:30"), text)
        assertFalse(text.contains("UTC"))
    }

    @Test
    fun h07ReplacesTheNSlotWithThePersonCount() {
        val text = display("MECP/3/H07 4pax", "en")
        assertTrue(text.contains("Have shelter / space for 4pax"))
        assertFalse(text.contains("[N]"))
    }

    @Test
    fun packChoiceUsesTheFirstPreferredLocalization() {
        assertEquals("zh-Hans", MECPCatalog.firstPreferredLocalization(listOf("zh-Hans")))
        val simplified = MECPCatalog.displayText("MECP/0/M01", "zh-Hans")
        assertTrue(simplified.contains("受伤"))
        assertFalse(simplified.contains("Injury"))
        assertTrue(display("MECP/0/M01", "de").contains("Verletzung"))
        val korean = display("MECP/0/M01 1pax", "ko")
        assertTrue(korean.contains("Injury"))
        assertTrue(korean.contains("1 person"))
        val koreanMany = display("MECP/0/M01 3pax", "ko")
        assertTrue(koreanMany.contains("3 people"))
    }

    @Test
    fun aCodeMissingFromEnglishUsesTheActivePackUnknownLabel() {
        val english = requireNotNull(MECPCatalog.languagePack("en"))
        assertEquals("Unknown code", english.unknownCode)
        assertTrue(display("MECP/0/Z99", "en").endsWith("Z99: Unknown code"))
        assertTrue(display("MECP/0/Z99", "de").endsWith("Unbekannter Code"))
    }

    @Test
    fun aPackWithNoUnknownLabelUsesTheLiteralFallback() {
        val pack = requireNotNull(
            MECPCatalog.LanguagePack.fromJson("""{"severities":{"0":{"local":"MAYDAY"}},"codes":{},"ui":{}}"""),
        )
        assertEquals(
            "MAYDAY Z99: Unknown code",
            MECPCatalog.displayText("MECP/0/Z99", "en", mapOf(ENGLISH_STEM to pack)),
        )
    }

    @Test
    fun everyEnglishCodeExistsInTheOtherPacks() {
        val english = requireNotNull(MECPCatalog.languagePack("en"))
        for (stem in PACK_STEMS.filter { it != "en" }) {
            val pack = requireNotNull(MECPCatalog.languagePack(stem))
            val missing = english.codes.keys.filter { pack.codes[it] == null }.sorted()
            assertEquals(emptyList(), missing, stem)
        }
    }

    @Test
    fun aFailedPackLoadReturnsTheInputUnchanged() {
        val input = "MECP/0/M01"
        val display = MECPCatalog.displayText(input, "en", emptyMap())
        assertEquals(input, display)
    }

    @Test
    fun textThatDoesNotDecodeIsUnchanged() {
        assertEquals("hello", MECPCatalog.displayText("hello", "en"))
        assertNull(MECPCatalog.reading("hello", "en"))
        assertFalse(MECPCatalog.canRead("hello"))
        assertFalse(MECPCatalog.canRead("MECP/invalid"))
        assertTrue(MECPCatalog.canRead(canonical))
    }

    @Test
    fun theBundledLicenseNamesAttribution() {
        val license = requireNotNull(MECPCatalog.licenseText())
        assertTrue(license.contains("Attribution 4.0 International"))
        assertNotNull(MECPCatalog.languagePack("zh-cn"))
    }

    @Test
    fun eachLocaleFormatsThePersonCountWithItsPluralRules() {
        val lines = listOf(
            Triple(1L, "en", "1 person"),
            Triple(3L, "en", "3 people"),
            Triple(1L, "de", "1 Person"),
            Triple(3L, "de", "3 Personen"),
            Triple(1L, "es", "1 persona"),
            Triple(3L, "es", "3 personas"),
            Triple(1L, "fr", "1 personne"),
            Triple(3L, "fr", "3 personnes"),
            Triple(1L, "it", "1 persona"),
            Triple(3L, "it", "3 persone"),
            Triple(1L, "nl", "1 persoon"),
            Triple(3L, "nl", "3 personen"),
            Triple(1L, "pt", "1 pessoa"),
            Triple(3L, "pt", "3 pessoas"),
            Triple(1L, "zh-Hans", "1 人"),
            Triple(3L, "zh-Hans", "3 人"),
            Triple(1L, "pl", "1 osoba"),
            Triple(2L, "pl", "2 osoby"),
            Triple(5L, "pl", "5 osób"),
            Triple(21L, "pl", "21 osób"),
            Triple(22L, "pl", "22 osoby"),
            Triple(1L, "ru", "1 человек"),
            Triple(2L, "ru", "2 человека"),
            Triple(5L, "ru", "5 человек"),
            Triple(21L, "ru", "21 человек"),
            Triple(22L, "ru", "22 человека"),
            Triple(1L, "uk", "1 людина"),
            Triple(2L, "uk", "2 людини"),
            Triple(5L, "uk", "5 людей"),
            Triple(21L, "uk", "21 людина"),
            Triple(22L, "uk", "22 людини"),
            Triple(1L, "ko", "1 person"),
            Triple(3L, "ko", "3 people"),
        )
        for ((count, localization, expected) in lines) {
            assertEquals(expected, quantityLine(count, localization), localization)
        }
    }

    private fun display(text: String, localization: String): String = MECPCatalog.displayText(text, localization)
}
