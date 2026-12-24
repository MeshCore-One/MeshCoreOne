package one.meshcore.simulator

import one.meshcore.map.LineStyle
import one.meshcore.map.PinStyle
import one.meshcore.remotenode.HistoryTimeRange
import one.meshcore.remotenode.LocationPathMapBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DemoLocationPathMapTest {
    private var counter = 0
    private val pinIds = { "pin-${counter++}" }

    @Test
    fun seededDemoTrackKeepsEveryPinAndFiveTrailSegments() {
        val seeded = MockDataProvider.nodeStatusSnapshots(SEEDED_TRACK_NOW_SECONDS)
        val path = LocationPathMapBuilder.build(seeded, decimatePins = false, newPinId = pinIds)
        val newest = seeded.last()
        assertEquals(seeded.size, path.points.size)
        assertEquals(SEEDED_TRAIL_SEGMENT_COUNT, path.lines.size)
        for (line in path.lines) {
            assertEquals(LineStyle.LOCATION_TRAIL, line.style)
        }
        val hero = path.points.last()
        assertEquals(PinStyle.LOCATION_FIX_LATEST, hero.pinStyle)
        assertEquals(newest.latitude, hero.coordinate.latitude)
        assertEquals(newest.longitude, hero.coordinate.longitude)
    }

    @Test
    fun seededTrackTimeBandsGrowFromWeekThroughAll() {
        val seeded = MockDataProvider.nodeStatusSnapshots(SEEDED_TRACK_NOW_SECONDS)
        val week = HistoryTimeRange.WEEK.filter(seeded, SEEDED_TRACK_NOW_SECONDS).size
        val month = HistoryTimeRange.MONTH.filter(seeded, SEEDED_TRACK_NOW_SECONDS).size
        val threeMonths = HistoryTimeRange.THREE_MONTHS.filter(seeded, SEEDED_TRACK_NOW_SECONDS).size
        val all = HistoryTimeRange.ALL.filter(seeded, SEEDED_TRACK_NOW_SECONDS).size
        assertTrue(week < month)
        assertTrue(month < threeMonths)
        assertTrue(threeMonths < all)
        assertEquals(seeded.size, all)
    }
}

private const val SEEDED_TRACK_NOW_SECONDS = 1_700_000_000.0
private const val SEEDED_TRAIL_SEGMENT_COUNT = 5
