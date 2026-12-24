package one.meshcore.map

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MaidenheadLocatorTest {
    @Test
    fun encodesKnownCoordinatesAtAllPrecisions() {
        val cases = listOf(
            EncodeCase(47.6062, -122.3321, MaidenheadLocator.Precision.FIELD, "CN"),
            EncodeCase(47.6062, -122.3321, MaidenheadLocator.Precision.SQUARE, "CN87"),
            EncodeCase(47.6062, -122.3321, MaidenheadLocator.Precision.SUBSQUARE, "CN87uo"),
            EncodeCase(48.0, -122.3321, MaidenheadLocator.Precision.SQUARE, "CN88"),
            EncodeCase(48.0 - 1e-6, -122.3321, MaidenheadLocator.Precision.SQUARE, "CN87"),
            EncodeCase(47.6062, -122.0, MaidenheadLocator.Precision.SQUARE, "CN97"),
            EncodeCase(47.6062, -122.0 - 1e-6, MaidenheadLocator.Precision.SQUARE, "CN87"),
            EncodeCase(47.0, -124.0, MaidenheadLocator.Precision.SQUARE, "CN87"),
            EncodeCase(90.0, -122.3321, MaidenheadLocator.Precision.FIELD, "CR"),
            EncodeCase(90.0.minus(1e-9), -122.3321, MaidenheadLocator.Precision.SUBSQUARE, "CR89ux"),
            EncodeCase(-90.0, -122.3321, MaidenheadLocator.Precision.FIELD, "CA"),
            EncodeCase(47.6062, 180.0, MaidenheadLocator.Precision.FIELD, "AN"),
            EncodeCase(47.6062, -180.0, MaidenheadLocator.Precision.FIELD, "AN"),
            EncodeCase(47.6062, 180.0 - 1e-9, MaidenheadLocator.Precision.SUBSQUARE, "RN97xo"),
            EncodeCase(0.0, 0.0, MaidenheadLocator.Precision.SQUARE, "JJ00"),
            EncodeCase(0.0, 0.0, MaidenheadLocator.Precision.SUBSQUARE, "JJ00aa"),
        )
        cases.forEach { case ->
            assertEquals(
                case.expected,
                MaidenheadLocator.encode(case.latitude, case.longitude, case.precision),
                "Failed for $case",
            )
        }
    }

    @Test
    fun outOfRangeAndNonFiniteValuesReturnNull() {
        assertNull(MaidenheadLocator.encode(Double.NaN, 0.0, MaidenheadLocator.Precision.FIELD))
        assertNull(MaidenheadLocator.encode(Double.POSITIVE_INFINITY, 0.0, MaidenheadLocator.Precision.FIELD))
        assertNull(MaidenheadLocator.encode(90.1, 0.0, MaidenheadLocator.Precision.FIELD))
        assertNull(MaidenheadLocator.encode(-90.1, 0.0, MaidenheadLocator.Precision.FIELD))
        assertNull(MaidenheadLocator.encode(0.0, 180.1, MaidenheadLocator.Precision.FIELD))
        assertNull(MaidenheadLocator.encode(0.0, -180.1, MaidenheadLocator.Precision.FIELD))
    }

    @Test
    fun everySubsquareSouthwestEdgeRoundTripsBackToItsCode() {
        val fields = "ABCDEFGHIJKLMNOPQR"
        val subsquares = "abcdefghijklmnopqrstuvwx"
        val fieldLonSpan = 20.0
        val fieldLatSpan = 10.0
        val squareLonSpan = 2.0
        val squareLatSpan = 1.0
        val subLonSpan = 5.0 / 60.0
        val subLatSpan = 2.5 / 60.0

        for (fieldIndex in fields.indices) {
            for (square in 0 until 10) {
                for (subIndex in subsquares.indices) {
                    val longitude = -180.0 +
                        fieldIndex * fieldLonSpan +
                        square * squareLonSpan +
                        subIndex * subLonSpan
                    val lonCode = "${fields[fieldIndex]}A${square}0${subsquares[subIndex]}a"
                    assertEquals(
                        lonCode,
                        MaidenheadLocator.encode(-90.0, longitude, MaidenheadLocator.Precision.SUBSQUARE),
                    )

                    val latitude = -90.0 +
                        fieldIndex * fieldLatSpan +
                        square * squareLatSpan +
                        subIndex * subLatSpan
                    val latCode = "A${fields[fieldIndex]}0${square}a${subsquares[subIndex]}"
                    assertEquals(
                        latCode,
                        MaidenheadLocator.encode(latitude, -180.0, MaidenheadLocator.Precision.SUBSQUARE),
                    )
                }
            }
        }
    }

    @Test
    fun spelledOutSeparatesCharactersWithSpacesForTalkBack() {
        assertEquals("C N 8 7 u o", MaidenheadLocator.spelledOutForAccessibility("CN87uo"))
        assertEquals("J J 0 0 a a", MaidenheadLocator.spelledOutForAccessibility(" JJ00aa "))
    }

    private data class EncodeCase(
        val latitude: Double,
        val longitude: Double,
        val precision: MaidenheadLocator.Precision,
        val expected: String,
    )
}
