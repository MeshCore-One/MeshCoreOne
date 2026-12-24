package one.meshcore.remotenode

import one.meshcore.map.LineStyle
import one.meshcore.map.MapPinIcon
import one.meshcore.map.PinStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocationPathMapBuilderTest {
    private var counter = 0
    private val pinIds = { "pin-${counter++}" }

    @Test
    fun emptyWhenNoValidFix() {
        val path = LocationPathMapBuilder.build(
            listOf(locationSnapshot(1.0, null, null), locationSnapshot(2.0, 0.0, 0.0)),
            newPinId = pinIds,
        )
        assertTrue(path.points.isEmpty())
        assertTrue(path.lines.isEmpty())
        assertTrue(path.reports.isEmpty())
    }

    @Test
    fun oneValidFixAmongInvalidSnapshotsStaysOnePoint() {
        val path = LocationPathMapBuilder.build(
            listOf(
                locationSnapshot(MISSING_FIX_SECONDS, null, null),
                locationSnapshot(NULL_ISLAND_SECONDS, 0.0, 0.0),
                locationSnapshot(KEPT_FIX_SECONDS, OLDER_LATITUDE, OLDER_LONGITUDE),
            ),
            newPinId = pinIds,
        )
        assertTrue(path.lines.isEmpty())
        assertEquals(1, path.points.size)
        val kept = path.points.single()
        assertEquals(OLDER_LATITUDE, kept.coordinate.latitude)
        assertEquals(OLDER_LONGITUDE, kept.coordinate.longitude)
    }

    @Test
    fun emptyInputYieldsNoPath() {
        val path = LocationPathMapBuilder.build(emptyList(), newPinId = pinIds)
        assertTrue(path.points.isEmpty())
        assertTrue(path.lines.isEmpty())
        assertTrue(path.reports.isEmpty())
    }

    @Test
    fun singleFixIsLoneHeroPinNoTrail() {
        val path = LocationPathMapBuilder.build(
            listOf(locationSnapshot(1.0, 37.0, -122.0, alt = 12.0)),
            newPinId = pinIds,
        )
        assertEquals(1, path.points.size)
        assertTrue(path.lines.isEmpty())
        val report = path.reports.values.single()
        assertEquals(12.0, report.altitude)
        assertEquals(37.0, report.coordinate.latitude)
    }

    @Test
    fun twoValidFixesYieldOneTrailOneDotAndTheHero() {
        val older = locationSnapshot(0.0, OLDER_LATITUDE, OLDER_LONGITUDE)
        val newer = locationSnapshot(ONE_HOUR_SECONDS, NEWER_LATITUDE, NEWER_LONGITUDE)
        val path = LocationPathMapBuilder.build(listOf(older, newer), newPinId = pinIds)
        assertEquals(1, path.lines.size)
        val trail = path.lines.single()
        assertEquals(2, trail.coordinates.size)
        assertEquals(LineStyle.LOCATION_TRAIL, trail.style)
        assertEquals(OLDER_LATITUDE, trail.coordinates.first().latitude)
        assertEquals(OLDER_LONGITUDE, trail.coordinates.first().longitude)
        assertEquals(NEWER_LATITUDE, trail.coordinates.last().latitude)
        assertEquals(NEWER_LONGITUDE, trail.coordinates.last().longitude)
        assertEquals(2, path.points.size)
        assertEquals(PinStyle.LOCATION_FIX, path.points.first().pinStyle)
        assertEquals(PinStyle.LOCATION_FIX_LATEST, path.points.last().pinStyle)
        assertEquals(OLDER_LATITUDE, path.points.first().coordinate.latitude)
        assertEquals(NEWER_LATITUDE, path.points.last().coordinate.latitude)
        assertTrue(path.points.none { it.isClusterable })
    }

    @Test
    fun consecutiveFixesJoinIntoOneTrail() {
        val path = LocationPathMapBuilder.build(
            listOf(
                locationSnapshot(0.0, 37.0, -122.0),
                locationSnapshot(60.0, 37.1, -122.1),
                locationSnapshot(120.0, 37.2, -122.2),
            ),
            newPinId = pinIds,
        )
        assertEquals(3, path.points.size)
        assertEquals(1, path.lines.size)
        assertEquals(3, path.lines.single().coordinates.size)
    }

    @Test
    fun trailPreservesAscendingInputOrder() {
        val path = LocationPathMapBuilder.build(
            listOf(
                locationSnapshot(0.0, OLDER_LATITUDE, OLDER_LONGITUDE),
                locationSnapshot(TEN_MINUTES_SECONDS, MIDDLE_TRAIL_LATITUDE, MIDDLE_TRAIL_LONGITUDE),
                locationSnapshot(TWENTY_MINUTES_SECONDS, NEWEST_TRAIL_LATITUDE, NEWEST_TRAIL_LONGITUDE),
            ),
            newPinId = pinIds,
        )
        assertEquals(1, path.lines.size)
        val trail = path.lines.single()
        assertEquals(OLDER_LATITUDE, trail.coordinates.first().latitude)
        assertEquals(NEWEST_TRAIL_LATITUDE, trail.coordinates.last().latitude)
    }

    @Test
    fun longSilenceBreaksTrailIntoSegments() {
        val gap = LocationPathMapBuilder.MAX_CONNECTED_INTERVAL_SECONDS + 1
        val path = LocationPathMapBuilder.build(
            listOf(
                locationSnapshot(0.0, 37.0, -122.0),
                locationSnapshot(60.0, 37.1, -122.1),
                locationSnapshot(60.0 + gap, 38.0, -121.0),
                locationSnapshot(120.0 + gap, 38.1, -121.1),
            ),
            newPinId = pinIds,
        )
        assertEquals(2, path.lines.size)
        assertEquals(2, path.lines[0].coordinates.size)
        assertEquals(2, path.lines[1].coordinates.size)
    }

    @Test
    fun longSilenceGivesTheTwoSegmentsDifferentIds() {
        val gap = LocationPathMapBuilder.MAX_CONNECTED_INTERVAL_SECONDS + 1
        val path = LocationPathMapBuilder.build(
            listOf(
                locationSnapshot(0.0, OLDER_LATITUDE, OLDER_LONGITUDE),
                locationSnapshot(ONE_MINUTE_SECONDS, NEWER_LATITUDE, NEWER_LONGITUDE),
                locationSnapshot(ONE_MINUTE_SECONDS + gap, MIDDLE_TRAIL_LATITUDE, FAR_LONGITUDE),
                locationSnapshot(TWO_MINUTES_SECONDS + gap, LATER_FAR_LATITUDE, LATER_FAR_LONGITUDE),
            ),
            newPinId = pinIds,
        )
        assertEquals(2, path.lines.size)
        assertEquals(2, path.lines[0].coordinates.size)
        assertEquals(2, path.lines[1].coordinates.size)
        val ids = path.lines.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertNotEquals(ids[0], ids[1])
    }

    @Test
    fun fixesWithinTheConnectedIntervalStayOneSegment() {
        val fixes = List(CADENCE_FIX_COUNT) { index ->
            locationSnapshot(
                index * FIFTEEN_MINUTES_SECONDS,
                OLDER_LATITUDE + index * CADENCE_LATITUDE_STEP,
                OLDER_LONGITUDE,
            )
        }
        val path = LocationPathMapBuilder.build(fixes, newPinId = pinIds)
        assertEquals(1, path.lines.size)
        val trail = path.lines.single()
        assertEquals(CADENCE_FIX_COUNT, trail.coordinates.size)
        assertEquals(OLDER_LATITUDE, trail.coordinates.first().latitude)
        assertEquals(
            OLDER_LATITUDE + (CADENCE_FIX_COUNT - 1) * CADENCE_LATITUDE_STEP,
            trail.coordinates.last().latitude,
        )
    }

    @Test
    fun loneFixPastAGapContributesNoSegment() {
        val gap = LocationPathMapBuilder.MAX_CONNECTED_INTERVAL_SECONDS + 1
        val path = LocationPathMapBuilder.build(
            listOf(
                locationSnapshot(0.0, OLDER_LATITUDE, OLDER_LONGITUDE),
                locationSnapshot(ONE_MINUTE_SECONDS, NEWER_LATITUDE, NEWER_LONGITUDE),
                locationSnapshot(ONE_MINUTE_SECONDS + gap, MIDDLE_TRAIL_LATITUDE, FAR_LONGITUDE),
            ),
            newPinId = pinIds,
        )
        assertEquals(1, path.lines.size)
        val trail = path.lines.single()
        assertEquals(2, trail.coordinates.size)
        assertEquals(OLDER_LATITUDE, trail.coordinates.first().latitude)
        assertEquals(NEWER_LATITUDE, trail.coordinates.last().latitude)
    }

    @Test
    fun everyPinMapsToAReportWithItsTimestampAndAltitude() {
        val oldest = locationSnapshot(0.0, OLDER_LATITUDE, OLDER_LONGITUDE, alt = OLDEST_ALTITUDE)
        val middle = locationSnapshot(
            FIFTEEN_MINUTES_SECONDS,
            NEWER_LATITUDE,
            NEWER_LONGITUDE,
            alt = null,
        )
        val newest = locationSnapshot(
            FIFTEEN_MINUTES_SECONDS + ONE_MINUTE_SECONDS,
            MIDDLE_TRAIL_LATITUDE,
            FAR_LONGITUDE,
            alt = HERO_ALTITUDE,
        )
        val snapshots = listOf(oldest, middle, newest)
        val path = LocationPathMapBuilder.build(snapshots, newPinId = pinIds)
        assertEquals(path.points.size, path.reports.size)
        for (point in path.points) {
            assertTrue(path.reports.containsKey(point.id))
        }
        val bySnapshot = path.reports.values.associateBy { it.snapshotId }
        assertEquals(snapshots.map { it.id }.toSet(), bySnapshot.keys)
        for (snapshot in snapshots) {
            val report = bySnapshot.getValue(snapshot.id)
            assertEquals(snapshot.timestamp, report.timestampSeconds)
            assertEquals(snapshot.altitude, report.altitude)
        }
        val hero = path.reports.getValue(path.points.last().id)
        assertEquals(HERO_ALTITUDE, hero.altitude)
        assertEquals(newest.id, hero.snapshotId)
    }

    @Test
    fun decimationCapsPreviewPinsButFullMapKeepsAll() {
        val many = (0 until 200).map { locationSnapshot(it.toDouble(), 37.0 + it * 0.001, -122.0) }
        val preview = LocationPathMapBuilder.build(many, decimatePins = true, newPinId = pinIds)
        assertTrue(preview.points.size <= LocationPathMapBuilder.MAX_PINS)
        val full = LocationPathMapBuilder.build(many, decimatePins = false, newPinId = pinIds)
        assertEquals(200, full.points.size)
    }

    @Test
    fun wideSetKeepsFiftyTwoPreviewPinsAndTheFullTrail() {
        val many = List(WIDE_SET_COUNT) { index ->
            locationSnapshot(
                index * TEN_MINUTES_SECONDS,
                OLDER_LATITUDE + index * WIDE_SET_LATITUDE_STEP,
                OLDER_LONGITUDE,
            )
        }
        val preview = LocationPathMapBuilder.build(many, decimatePins = true, newPinId = pinIds)
        assertEquals(PREVIEW_PIN_COUNT, preview.points.size)
        assertTrue(preview.points.size <= LocationPathMapBuilder.MAX_PINS)
        assertEquals(1, preview.lines.size)
        assertEquals(WIDE_SET_COUNT, preview.lines.single().coordinates.size)
    }

    @Test
    fun decimationOffKeepsAPinAndReportForEveryFix() {
        val many = List(WIDE_SET_COUNT) { index ->
            locationSnapshot(
                index * TEN_MINUTES_SECONDS,
                OLDER_LATITUDE + index * WIDE_SET_LATITUDE_STEP,
                OLDER_LONGITUDE,
            )
        }
        val full = LocationPathMapBuilder.build(many, decimatePins = false, newPinId = pinIds)
        assertEquals(WIDE_SET_COUNT, full.points.size)
        assertEquals(WIDE_SET_COUNT, full.reports.size)
    }

    @Test
    fun onlyTheLatestOfFiveFixesIsTheHero() {
        val fixes = List(HERO_SET_COUNT) { index ->
            locationSnapshot(
                index * TEN_MINUTES_SECONDS,
                OLDER_LATITUDE + index * CADENCE_LATITUDE_STEP,
                OLDER_LONGITUDE,
            )
        }
        val path = LocationPathMapBuilder.build(fixes, decimatePins = false, newPinId = pinIds)
        assertEquals(HERO_SET_COUNT, path.points.size)
        for (point in path.points.dropLast(1)) {
            assertEquals(PinStyle.LOCATION_FIX, point.pinStyle)
        }
        assertEquals(PinStyle.LOCATION_FIX_LATEST, path.points.last().pinStyle)
    }

    @Test
    fun nineFixesUseEveryRecencyBucket() {
        val fixes = List(RECENCY_RAMP_FIX_COUNT) { index ->
            locationSnapshot(
                index * TEN_MINUTES_SECONDS,
                OLDER_LATITUDE + index * CADENCE_LATITUDE_STEP,
                OLDER_LONGITUDE,
            )
        }
        val grades = LocationPathMapBuilder.build(fixes, decimatePins = false, newPinId = pinIds)
            .points
            .dropLast(1)
            .map { checkNotNull(it.hopIndex) }
        assertEquals(0, grades.first())
        assertEquals(MapPinIcon.RECENCY_BUCKET_COUNT - 1, grades.last())
        assertEquals(grades.sorted(), grades)
        assertEquals(MapPinIcon.RECENCY_BUCKET_COUNT, grades.toSet().size)
    }

    @Test
    fun theTrailIsNeverDrawnInTheProvenRouteStyle() {
        val path = LocationPathMapBuilder.build(
            listOf(
                locationSnapshot(0.0, 37.0, -122.0),
                locationSnapshot(60.0, 37.1, -122.1),
                locationSnapshot(120.0, 37.2, -122.2),
            ),
            newPinId = pinIds,
        )
        for (line in path.lines) {
            assertNotEquals(LineStyle.MESSAGE_PATH, line.style, "a location trail must not read as a route")
            assertEquals(LineStyle.LOCATION_TRAIL, line.style)
        }
    }

    @Test
    fun pinsUseTheLocationFixStylesNotNodeKinds() {
        val path = LocationPathMapBuilder.build(
            listOf(
                locationSnapshot(0.0, 37.0, -122.0),
                locationSnapshot(60.0, 37.1, -122.1),
                locationSnapshot(120.0, 37.2, -122.2),
            ),
            newPinId = pinIds,
        )
        assertEquals(PinStyle.LOCATION_FIX_LATEST, path.points.last().pinStyle)
        for (point in path.points.dropLast(1)) {
            assertEquals(PinStyle.LOCATION_FIX, point.pinStyle)
        }
    }

    @Test
    fun dotsSpanTheWholeRecencyRampOldestToNewest() {
        val many = (0 until 200).map { locationSnapshot(it.toDouble(), 37.0 + it * 0.001, -122.0) }
        val dots = LocationPathMapBuilder.build(many, newPinId = pinIds).points.dropLast(1)

        assertEquals(0, dots.first().hopIndex)
        assertEquals(MapPinIcon.RECENCY_BUCKET_COUNT - 1, dots.last().hopIndex)
        assertEquals(
            dots.map { it.hopIndex }.sortedBy { it ?: 0 },
            dots.map { it.hopIndex },
            "recency must rise monotonically along the trail",
        )
        assertNull(LocationPathMapBuilder.build(many, newPinId = pinIds).points.last().hopIndex)
    }

    @Test
    fun aSingleDotSitsAtTheOldestGrade() {
        val path = LocationPathMapBuilder.build(
            listOf(locationSnapshot(0.0, 37.0, -122.0), locationSnapshot(60.0, 37.1, -122.1)),
            newPinId = pinIds,
        )
        assertEquals(2, path.points.size)
        assertEquals(0, path.points.first().hopIndex)
    }

    @Test
    fun latestFixScansFromNewestEnd() {
        val fix = LocationPathMapBuilder.latestFix(
            listOf(
                locationSnapshot(0.0, 37.0, -122.0),
                locationSnapshot(1.0, 38.0, -121.0),
                locationSnapshot(2.0, null, null),
            ),
        )
        assertEquals(38.0, fix?.latitude)
        assertNull(LocationPathMapBuilder.latestFix(listOf(locationSnapshot(0.0, 0.0, 0.0))))
    }

    @Test
    fun latestFixKeepsTheLastValidLongitude() {
        val fix = LocationPathMapBuilder.latestFix(
            listOf(
                locationSnapshot(0.0, OLDER_LATITUDE, OLDER_LONGITUDE),
                locationSnapshot(ONE_HOUR_SECONDS, MIDDLE_TRAIL_LATITUDE, MIDDLE_TRAIL_LONGITUDE),
                locationSnapshot(TWO_HOURS_SECONDS, null, null),
            ),
        )
        assertEquals(MIDDLE_TRAIL_LATITUDE, fix?.latitude)
        assertEquals(MIDDLE_TRAIL_LONGITUDE, fix?.longitude)
    }

    @Test
    fun latestFixIsEmptyForAMissingCoordinateAndAZeroCoordinate() {
        val fix = LocationPathMapBuilder.latestFix(
            listOf(
                locationSnapshot(0.0, null, null),
                locationSnapshot(ONE_HOUR_SECONDS, 0.0, 0.0),
            ),
        )
        assertNull(fix)
    }

    @Test
    fun latestFixPreviewIsOneHeroPinWithNoTrail() {
        val snapshots = listOf(
            locationSnapshot(0.0, 37.0, -122.0),
            locationSnapshot(1.0, 38.0, -121.0),
            locationSnapshot(2.0, null, null),
        )
        val preview = LocationPathMapBuilder.preview(snapshots, showsFullPath = false, newPinId = pinIds)
        assertEquals(1, preview.points.size)
        assertEquals(PinStyle.LOCATION_FIX_LATEST, preview.points.single().pinStyle)
        assertEquals(38.0, preview.points.single().coordinate.latitude)
        assertTrue(preview.lines.isEmpty())

        val full = LocationPathMapBuilder.preview(snapshots, showsFullPath = true, newPinId = pinIds)
        assertEquals(2, full.points.size)
        assertEquals(1, full.lines.size)
    }
}

private const val MISSING_FIX_SECONDS = 0.0
private const val NULL_ISLAND_SECONDS = 1.0
private const val KEPT_FIX_SECONDS = 2.0
private const val ONE_MINUTE_SECONDS = 60.0
private const val TWO_MINUTES_SECONDS = 120.0
private const val FAR_LONGITUDE = -121.0
private const val LATER_FAR_LATITUDE = 38.1
private const val LATER_FAR_LONGITUDE = -121.1
private const val TEN_MINUTES_SECONDS = 10.0 * 60.0
private const val TWENTY_MINUTES_SECONDS = 20.0 * 60.0
private const val MIDDLE_TRAIL_LATITUDE = 38.0
private const val MIDDLE_TRAIL_LONGITUDE = -123.0
private const val NEWEST_TRAIL_LATITUDE = 39.0
private const val NEWEST_TRAIL_LONGITUDE = -124.0
private const val FIFTEEN_MINUTES_SECONDS = 15.0 * 60.0
private const val CADENCE_FIX_COUNT = 5
private const val CADENCE_LATITUDE_STEP = 0.01
private const val OLDEST_ALTITUDE = 10.0
private const val HERO_ALTITUDE = 42.0
private const val HERO_SET_COUNT = 5
private const val RECENCY_RAMP_FIX_COUNT = 9
private const val WIDE_SET_COUNT = 200
private const val PREVIEW_PIN_COUNT = 52
private const val WIDE_SET_LATITUDE_STEP = 0.001
private const val ONE_HOUR_SECONDS = 60.0 * 60.0
private const val TWO_HOURS_SECONDS = 2.0 * ONE_HOUR_SECONDS
private const val OLDER_LATITUDE = 37.0
private const val OLDER_LONGITUDE = -122.0
private const val NEWER_LATITUDE = 37.1
private const val NEWER_LONGITUDE = -122.1
