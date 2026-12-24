package one.meshcore.battery

import one.meshcore.meshcore.BatteryInfo
import kotlin.test.Test
import kotlin.test.assertEquals

class BatteryDisplayTest {
    private val liIon = OCVPreset.LI_ION.ocvArray

    @Test
    fun percentAndTierFollowOcvCurveAcrossBoundaryReadings() {
        val percentCases = listOf(
            3000 to 0,
            3100 to 0,
            3109 to 0,
            3110 to 1,
            3300 to 10,
            3305 to 10,
            3306 to 11,
            3425 to 20,
            3426 to 21,
            3700 to 48,
            3720 to 50,
            3723 to 50,
            3724 to 51,
            4182 to 99,
            4183 to 100,
            4190 to 100,
            4200 to 100,
        )
        for ((mv, expectedPercent) in percentCases) {
            assertEquals(expectedPercent, BatteryDisplay.percent(BatteryInfo(level = mv), liIon), "mv=$mv")
            assertEquals("$expectedPercent%", BatteryDisplay.percentText(BatteryInfo(level = mv), liIon), "mv=$mv")
        }

        val tierCases = listOf(
            3300 to BatteryTier.CRITICAL,
            3305 to BatteryTier.CRITICAL,
            3306 to BatteryTier.LOW,
            3420 to BatteryTier.LOW,
            3425 to BatteryTier.LOW,
            3426 to BatteryTier.MEDIUM,
            3630 to BatteryTier.MEDIUM,
            3720 to BatteryTier.MEDIUM,
            3723 to BatteryTier.MEDIUM,
            3724 to BatteryTier.FULL,
            3990 to BatteryTier.FULL,
            4200 to BatteryTier.FULL,
        )
        for ((mv, expectedTier) in tierCases) {
            assertEquals(expectedTier, BatteryDisplay.tier(BatteryInfo(level = mv), liIon), "mv=$mv")
        }
    }

    @Test
    fun voltageTextAndPresenceHandleZeroRoundingAndNegative() {
        val voltageCases = listOf(
            -5 to "0.00v",
            0 to "0.00v",
            4 to "0.00v",
            5 to "0.01v",
            14 to "0.01v",
            15 to "0.02v",
            994 to "0.99v",
            995 to "1.00v",
            1005 to "1.00v",
            1006 to "1.01v",
            3700 to "3.70v",
            3704 to "3.70v",
            3705 to "3.71v",
            3994 to "3.99v",
            3995 to "4.00v",
            4200 to "4.20v",
        )
        for ((mv, expected) in voltageCases) {
            assertEquals(expected, BatteryDisplay.voltageText(BatteryInfo(level = mv)), "mv=$mv")
        }

        listOf(0 to false, 1 to true, 3700 to true).forEach { (mv, expected) ->
            assertEquals(expected, BatteryDisplay.isBatteryPresent(BatteryInfo(level = mv)), "mv=$mv")
        }
    }

    @Test
    fun storageUsedPercentHandlesValidClampedAndMissingTotals() {
        val cases = listOf(
            Triple(null, null, null),
            Triple(10, 0, null),
            Triple(10, -1, null),
            Triple(10, null, null),
            Triple(null, 1000, null),
            Triple(0, 1000, 0),
            Triple(1, 1000, 0),
            Triple(-2000, 1000, 0),
            Triple(1, 6, 16),
            Triple(250, 1000, 25),
            Triple(999, 1000, 99),
            Triple(1000, 1000, 100),
            Triple(2000, 1000, 100),
        )
        for ((used, total, expected) in cases) {
            assertEquals(
                expected,
                BatteryDisplay.storageUsedPercent(
                    BatteryInfo(level = 50, usedStorageKB = used?.toLong(), totalStorageKB = total?.toLong()),
                ),
                "used=$used total=$total",
            )
        }
    }
}
