package one.meshcore.battery

import one.meshcore.model.Uuid
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class BatteryCurveVertexTest {
    @Test
    fun yDomainRoundsThePadToATenthOfAVolt() {
        val domain = batteryCurveYDomain(PREVIEW_OCV)
        assertEquals(3.0, domain.start)
        assertEquals(4.3, domain.endInclusive)
    }

    @Test
    fun aPadBelowZeroRoundsDown() {
        val domain = batteryCurveYDomain(listOf(50))
        assertEquals(-0.1, domain.start, absoluteTolerance = 1e-9)
        assertEquals(0.2, domain.endInclusive, absoluteTolerance = 1e-9)
    }

    @Test
    fun anEmptyCurveUsesTheDefaultDomain() {
        val domain = batteryCurveYDomain(emptyList())
        assertEquals(1.0, domain.start)
        assertEquals(4.5, domain.endInclusive)
        assertTrue(batteryCurveVertices(emptyList()).isEmpty())
    }

    @Test
    fun aConstantCurveKeepsANonZeroSpan() {
        val samples = List(PREVIEW_OCV.size) { CONSTANT_MV }
        val domain = batteryCurveYDomain(samples)
        assertEquals(3.6, domain.start, absoluteTolerance = 1e-9)
        assertEquals(3.8, domain.endInclusive, absoluteTolerance = 1e-9)
        val vertices = batteryCurveVertices(samples)
        assertEquals(PREVIEW_OCV.size, vertices.size)
        assertTrue(vertices.all { abs(it.yFraction - 0.5) < 1e-6 })
    }

    @Test
    fun previewSamplesStayStraightFromEmptyToFull() {
        val vertices = batteryCurveVertices(PREVIEW_OCV)
        assertEquals(PREVIEW_OCV.size, vertices.size)
        assertEquals(List(PREVIEW_OCV.size) { it / 10.0 }, vertices.map { it.xFraction })
        assertEquals(PREVIEW_OCV.last() / MILLIVOLTS_PER_VOLT, vertices.first().volts)
        assertEquals(PREVIEW_OCV.first() / MILLIVOLTS_PER_VOLT, vertices.last().volts)
        assertEquals(0.1 / 1.3, vertices.first().yFraction, absoluteTolerance = 1e-4)
    }

    @Test
    fun percentTicksAndVoltLabelsKeepTheRoundedEnds() {
        assertEquals(listOf(0.0, 0.25, 0.5, 0.75, 1.0), batteryCurveXTicks())
        val hundredths = batteryCurveYTickHundredths(PREVIEW_OCV)
        assertEquals(300L, hundredths.first())
        assertEquals(430L, hundredths.last())
        assertEquals(3.0, hundredths.first() / HUNDREDTHS_PER_VOLT)
        assertEquals(4.3, hundredths.last() / HUNDREDTHS_PER_VOLT)
        assertEquals("3.0", batteryVoltLabel(hundredths.first()))
        assertEquals("4.3", batteryVoltLabel(hundredths.last()))
        assertEquals("-0.1", batteryVoltLabel(-10))
        assertEquals("3.65", batteryVoltLabel(365))
        assertEquals("0", batteryPercentLabel(0.0))
        assertEquals("100", batteryPercentLabel(1.0))
    }

    private companion object {
        const val CONSTANT_MV = 3700
        const val MILLIVOLTS_PER_VOLT = 1000.0
        const val HUNDREDTHS_PER_VOLT = 100.0
        val PREVIEW_OCV = listOf(4190, 4050, 3990, 3890, 3800, 3720, 3630, 3530, 3420, 3300, 3100)
    }
}

class LowBatteryAlertPolicyTest {
    @Test
    fun allowedThresholdsAndCadenceMatchTheSpec() {
        assertEquals(listOf(5, 10, 15, 20, 25, 30), LowBatteryAlertPolicy.ALLOWED_THRESHOLDS)
        assertEquals(5, LowBatteryAlertPolicy.CRITICAL_FLOOR)
        assertEquals(30, LowBatteryAlertPolicy.MAXIMUM_THRESHOLD)
        assertEquals(5, LowBatteryAlertPolicy.THRESHOLD_STEP)
        assertEquals(20, LowBatteryAlertPolicy.DEFAULT_THRESHOLD)
        assertEquals(5, LowBatteryAlertPolicy.REARM_HYSTERESIS)
        assertEquals(listOf(20, 5), LowBatteryAlertPolicy(20).thresholds)
        assertEquals(LowBatteryAlertPolicy(20), LowBatteryAlertPolicy(22))
        assertEquals(120.seconds, BatteryRefreshCadence.REFRESH_INTERVAL)
        assertEquals(900.seconds, BatteryRefreshCadence.BACKGROUND_INTERVAL)
        assertTrue(BatteryRefreshCadence.isFetchOverdue(elapsedSinceLastSuccess = null))
        assertTrue(BatteryRefreshCadence.isFetchOverdue(elapsedSinceLastSuccess = 900.seconds))
        assertEquals(false, BatteryRefreshCadence.isFetchOverdue(elapsedSinceLastSuccess = 899.seconds))
    }

    @Test
    fun everyAllowedValueBuildsTheAlertLadder() {
        for (value in LowBatteryAlertPolicy.ALLOWED_THRESHOLDS) {
            val policy = LowBatteryAlertPolicy(value)
            assertEquals(value, policy.threshold)
            if (value == LowBatteryAlertPolicy.CRITICAL_FLOOR) {
                assertEquals(listOf(LowBatteryAlertPolicy.CRITICAL_FLOOR), policy.thresholds)
            } else {
                assertEquals(listOf(value, LowBatteryAlertPolicy.CRITICAL_FLOOR), policy.thresholds)
            }
        }
    }

    @Test
    fun outOfRangeValuesNormalizeToAFivePercentStep() {
        val cases = listOf(
            -4 to 5,
            0 to 5,
            4 to 5,
            7 to 5,
            8 to 10,
            12 to 10,
            13 to 15,
            22 to 20,
            23 to 25,
            27 to 25,
            28 to 30,
            31 to 30,
            100 to 30,
        )
        for ((input, expected) in cases) {
            assertEquals(expected, LowBatteryAlertPolicy.normalizedThreshold(input), "input=$input")
            assertEquals(expected, LowBatteryAlertPolicy(input).threshold, "policy input=$input")
        }
        for (value in LowBatteryAlertPolicy.ALLOWED_THRESHOLDS) {
            assertEquals(value, LowBatteryAlertPolicy.normalizedThreshold(value))
        }
    }
}

class LowBatteryAlertTrackerTest {
    @Test
    fun crossingIsAnnouncedOnceUntilBatteryRecoversWithHysteresis() {
        val tracker = LowBatteryAlertTracker()
        val policy = LowBatteryAlertPolicy(20)
        val radioID = Uuid.normalized("10000000-0000-4000-8000-000000000001")

        val crossed = tracker.unnotifiedCrossedThresholds(20, radioID, policy)
        assertEquals(listOf(20), crossed)
        tracker.markNotified(crossed, radioID)

        for (rebound in 21..24) {
            tracker.rearmRecovered(rebound, radioID)
            assertTrue(tracker.unnotifiedCrossedThresholds(20, radioID, policy).isEmpty())
        }

        tracker.rearmRecovered(25, radioID)
        assertEquals(listOf(20), tracker.unnotifiedCrossedThresholds(19, radioID, policy))
    }

    @Test
    fun recoveryRearmsOnlyTheThresholdsTheBatteryHasCleared() {
        val tracker = LowBatteryAlertTracker()
        val policy = LowBatteryAlertPolicy(20)
        val radioID = Uuid.normalized("10000000-0000-4000-8000-000000000001")
        tracker.markNotified(listOf(20, 5), radioID)

        tracker.rearmRecovered(10, radioID)
        assertEquals(listOf(5), tracker.unnotifiedCrossedThresholds(4, radioID, policy))
    }

    @Test
    fun jumpBelowBothLevelsIsOneCrossingThatMarksBoth() {
        val tracker = LowBatteryAlertTracker()
        val policy = LowBatteryAlertPolicy(20)
        val radioID = Uuid.normalized("10000000-0000-4000-8000-000000000001")

        assertTrue(tracker.unnotifiedCrossedThresholds(30, radioID, policy).isEmpty())
        val crossed = tracker.unnotifiedCrossedThresholds(4, radioID, policy)
        assertEquals(listOf(20, 5), crossed)
        tracker.markNotified(crossed, radioID)
        assertTrue(tracker.unnotifiedCrossedThresholds(4, radioID, policy).isEmpty())
    }

    @Test
    fun twoRadiosKeepSeparateAlertState() {
        val tracker = LowBatteryAlertTracker()
        val policy = LowBatteryAlertPolicy(20)
        val first = Uuid.normalized("10000000-0000-4000-8000-000000000001")
        val second = Uuid.normalized("10000000-0000-4000-8000-000000000002")
        tracker.markNotified(listOf(20), first)

        assertTrue(tracker.unnotifiedCrossedThresholds(18, first, policy).isEmpty())
        assertEquals(listOf(20), tracker.unnotifiedCrossedThresholds(18, second, policy))
    }

    @Test
    fun changingThresholdMidSessionAlertsOnlyForALevelNotYetSent() {
        val tracker = LowBatteryAlertTracker()
        val radioID = Uuid.normalized("10000000-0000-4000-8000-000000000001")
        val original = LowBatteryAlertPolicy(20)
        tracker.markNotified(tracker.unnotifiedCrossedThresholds(18, radioID, original), radioID)

        val lowered = LowBatteryAlertPolicy(15)
        assertTrue(tracker.unnotifiedCrossedThresholds(18, radioID, lowered).isEmpty())
        assertEquals(listOf(15), tracker.unnotifiedCrossedThresholds(14, radioID, lowered))

        val raisedTracker = LowBatteryAlertTracker()
        val tight = LowBatteryAlertPolicy(10)
        raisedTracker.markNotified(raisedTracker.unnotifiedCrossedThresholds(4, radioID, tight), radioID)
        val raised = LowBatteryAlertPolicy(20)
        assertEquals(listOf(20), raisedTracker.unnotifiedCrossedThresholds(4, radioID, raised))
    }

    @Test
    fun unmarkingARejectedAlertLetsTheSameCrossingPostAgain() {
        val tracker = LowBatteryAlertTracker()
        val policy = LowBatteryAlertPolicy(20)
        val radioID = Uuid.normalized("10000000-0000-4000-8000-000000000001")
        tracker.markNotified(listOf(20, 5), radioID)
        tracker.unmarkNotified(listOf(20, 5), radioID)
        assertEquals(listOf(20, 5), tracker.unnotifiedCrossedThresholds(4, radioID, policy))
    }
}
