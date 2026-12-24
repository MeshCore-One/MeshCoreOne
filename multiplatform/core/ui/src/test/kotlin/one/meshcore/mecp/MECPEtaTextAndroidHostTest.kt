package one.meshcore.mecp

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MECPEtaTextAndroidHostTest {
    @Test
    fun anR03EtaReadsAsALocalizedDuration() {
        assertEquals("URGENT ETA 15 minutes", MECPCatalog.displayText("MECP/1/R03 15", "en"))
        assertEquals("URGENT ETA 2 hours", MECPCatalog.displayText("MECP/1/R03 2h", "en"))
        assertEquals("URGENT ETA 1 hour, 30 minutes", MECPCatalog.displayText("MECP/1/R03 1h30min", "en"))
        for (localization in listOf("de", "es", "fr", "it", "nl", "pl", "pt", "ru", "uk", "zh-Hans")) {
            val text = MECPCatalog.displayText("MECP/1/R03 15", localization)
            assertFalse(text.contains("["), localization)
            assertTrue(text.contains("15"), localization)
        }
    }
}
