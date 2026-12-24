package one.meshcore.mecp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MECPDecodeTest {
    @Test
    fun emptyStringBarePrefixBadSeverityAndLowercasePrefixAreNull() {
        assertNull(MECPDecode.decode(""))
        assertNull(MECPDecode.decode("MECP/"))
        assertNull(MECPDecode.decode("MECP/5/M01"))
        assertNull(MECPDecode.decode("mecp/0/M01"))
    }

    @Test
    fun aMessageNeedsTheSlashAfterTheSeverityAndAtLeastOneCode() {
        assertNull(MECPDecode.decode("MECP/0"))
        assertNull(MECPDecode.decode("MECP/0XM01"))
        assertNull(MECPDecode.decode("MECP/0/"))
        assertNull(MECPDecode.decode("MECP/01/M01"))
        assertNull(MECPDecode.decode("MECP/1/t05 x"))
        assertNull(MECPDecode.decode("MECP/0/M011"))
    }

    @Test
    fun codesStopAtTheFirstTokenThatIsNotACode() {
        val message = requireNotNull(MECPDecode.decode("MECP/1/M09 12pax T03"))
        assertEquals(listOf("M09"), message.codes)
        assertEquals(12L, message.personCount)
        assertEquals("T03", message.displayTail)
    }

    @Test
    fun drillAndBeaconCodesAreOrdinaryCodes() {
        val drill = requireNotNull(MECPDecode.decode("MECP/0/D01 M01"))
        assertEquals(listOf("D01", "M01"), drill.codes)
        assertNull(drill.freetext)
        val beacon = requireNotNull(MECPDecode.decode("MECP/0/B01 M01"))
        assertEquals(listOf("B01", "M01"), beacon.codes)
        assertNull(beacon.freetext)
    }

    @Test
    fun codesAndFreeTextAreSeparatedByExactlyOneSpace() {
        assertNull(MECPDecode.decode("MECP/0/M01  M02"))
        assertNull(MECPDecode.decode("MECP/0/M01\tM02"))
        assertNull(MECPDecode.decode("MECP/0/M01\u00A0help"))
        assertNull(MECPDecode.decode("MECP/1/R03  15"))
        assertNull(MECPDecode.decode("MECP/1/T05 "))
        assertNull(MECPDecode.decode("MECP/1/T05 help "))
        assertNull(MECPDecode.decode("MECP/1/T05 help\t"))
    }

    @Test
    fun aCodeShapedWordThatIsNotAWholeCodeStartsTheFreeText() {
        val glued = requireNotNull(MECPDecode.decode("MECP/1/T05 T05x"))
        assertEquals(listOf("T05"), glued.codes)
        assertEquals("T05x", glued.freetext)
        val spaced = requireNotNull(MECPDecode.decode("MECP/1/T05 T05  x"))
        assertEquals(listOf("T05"), spaced.codes)
        assertEquals("T05  x", spaced.freetext)
    }

    @Test
    fun freeTextIsKeptAsSent() {
        val message = requireNotNull(MECPDecode.decode("MECP/3/L01 see  you\tthere"))
        assertEquals("see  you\tthere", message.freetext)
    }

    @Test
    fun oneTrailingLineEndingIsRemovedBeforeMatching() {
        for (input in listOf("MECP/2/B03\n", "MECP/2/B03\r", "MECP/2/B03\r\n")) {
            val message = requireNotNull(MECPDecode.decode(input))
            assertEquals(listOf("B03"), message.codes)
            assertNull(message.freetext)
        }
        val text = requireNotNull(MECPDecode.decode("MECP/3/L01 see you\r\n"))
        assertEquals("see you", text.freetext)
        assertNull(MECPDecode.decode("MECP/2/B03\n\n"))
        assertNull(MECPDecode.decode("MECP/2/B03\n\r"))
        assertNull(MECPDecode.decode("MECP/2/B03\r\n\r\n"))
    }

    @Test
    fun aLineBreakInsideTheMessageIsNotMecp() {
        for (lineBreak in listOf("\n", "\r", "\r\n", "\u000C", "\u0085", "\u2028", "\u2029")) {
            assertNull(MECPDecode.decode("MECP/3/L01 a${lineBreak}b"))
        }
    }

    @Test
    fun anR03EtaFillsEtaAndClearsTheTail() {
        val spaced = requireNotNull(MECPDecode.decode("MECP/1/R03 15"))
        assertEquals(15L, spaced.eta)
        assertNull(spaced.displayTail)
        val kept = requireNotNull(MECPDecode.decode("MECP/1/R03 15 near"))
        assertEquals(15L, kept.eta)
        assertEquals("near", kept.displayTail)
    }

    @Test
    fun aPersonCountMustStandBetweenBoundaries() {
        for (tail in listOf("x4pax", "3paxmore", "#4pax", "*4pax*", "4pax\u000Bwater", "0pax")) {
            assertNull(MECPDecode.decode("MECP/1/S01 $tail")?.personCount, tail)
        }
    }

    @Test
    fun aPersonCountAcceptsSpaceCaseLeadingZerosAndBoundaryPunctuation() {
        val tails = listOf(
            "4 pax",
            "4PAX",
            "4Pax.",
            "04pax",
            "(4pax)",
            "4pax\u00A0water",
            "4pax\u2009water",
            "\u201C4pax\u201D",
            "need,4pax",
        )
        for (tail in tails) {
            assertEquals(4L, MECPDecode.decode("MECP/1/S01 $tail")?.personCount, tail)
        }
    }

    @Test
    fun aZeroPersonCountIsSkippedForALaterOne() {
        val message = requireNotNull(MECPDecode.decode("MECP/1/S01 0pax 2pax"))
        assertEquals(2L, message.personCount)
        assertEquals("0pax", message.displayTail)
    }

    @Test
    fun aPersonCountWithoutBoundariesIsSkippedForALaterOne() {
        val before = requireNotNull(MECPDecode.decode("MECP/1/S01 x4pax 2pax"))
        assertEquals(2L, before.personCount)
        assertEquals("x4pax", before.displayTail)
        val after = requireNotNull(MECPDecode.decode("MECP/1/S01 4paxy 2pax"))
        assertEquals(2L, after.personCount)
        assertEquals("4paxy", after.displayTail)
    }

    @Test
    fun aSpacedPersonCountIsRemovedFromTheTail() {
        val message = requireNotNull(MECPDecode.decode("MECP/1/S01 4 pax water"))
        assertEquals(4L, message.personCount)
        assertEquals("water", message.displayTail)
    }

    @Test
    fun aLeadingSpacedPersonCountIsNotAnR03Eta() {
        val alone = requireNotNull(MECPDecode.decode("MECP/2/R03 4 pax"))
        assertNull(alone.eta)
        assertEquals(4L, alone.personCount)
        assertNull(alone.displayTail)
        val followed = requireNotNull(MECPDecode.decode("MECP/2/R03 4 pax water"))
        assertNull(followed.eta)
        assertEquals(4L, followed.personCount)
        assertEquals("water", followed.displayTail)
        val padded = requireNotNull(MECPDecode.decode("MECP/2/R03 04 pax water"))
        assertNull(padded.eta)
        assertEquals(4L, padded.personCount)
        assertEquals("water", padded.displayTail)
        val separate = requireNotNull(MECPDecode.decode("MECP/2/R03 45 4pax"))
        assertEquals(45L, separate.eta)
        assertEquals(4L, separate.personCount)
        assertNull(separate.displayTail)
    }

    @Test
    fun aPersonCountTooLargeForLongStaysInTheTail() {
        val message = requireNotNull(MECPDecode.decode("MECP/1/S01 99999999999999999999pax"))
        assertNull(message.personCount)
        assertEquals("99999999999999999999pax", message.displayTail)
    }

    @Test
    fun aTimestampIsClaimedAtABoundaryAndRemovedFromTheTail() {
        val punctuated = requireNotNull(MECPDecode.decode("MECP/1/M01 arrived @1430."))
        assertEquals("1430", punctuated.timestampHHMM)
        assertEquals("arrived .", punctuated.displayTail)
        val invalid = requireNotNull(MECPDecode.decode("MECP/3/R01 @2400 @1430"))
        assertEquals("1430", invalid.timestampHHMM)
        assertEquals("@2400", invalid.displayTail)
        val accepted = requireNotNull(MECPDecode.decode("MECP/0/M01 @1430 @en"))
        assertEquals("1430", accepted.timestampHHMM)
        assertEquals("@en", accepted.displayTail)
    }

    @Test
    fun decodeKeepsAStringLongerThanTheSenderByteBudget() {
        assertEquals(200, MECPMessage.MAX_UTF8_BYTES)
        val input = "MECP/0/M01 " + "A".repeat(MECPMessage.MAX_UTF8_BYTES)
        val message = requireNotNull(MECPDecode.decode(input))
        assertEquals(MECPMessage.Severity.MAYDAY, message.severity)
        assertEquals(listOf("M01"), message.codes)
        assertEquals("A".repeat(MECPMessage.MAX_UTF8_BYTES), message.freetext)
        assertTrue(input.length > MECPMessage.MAX_UTF8_BYTES)
    }
}
