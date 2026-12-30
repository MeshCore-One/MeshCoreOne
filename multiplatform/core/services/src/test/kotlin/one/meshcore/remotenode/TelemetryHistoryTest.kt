package one.meshcore.remotenode

import one.meshcore.backup.NeighborSnapshotEntry
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.TelemetrySnapshotEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TelemetryHistoryTest {
    private val nodeKey = testPublicKey()
    private val now = 1_000_000.0
    private val day = 86_400.0

    private fun snapshot(
        id: Int,
        timestamp: Double,
        battery: Int? = null,
        telemetry: List<TelemetrySnapshotEntry>? = null,
        neighbors: List<NeighborSnapshotEntry>? = null,
    ): NodeStatusSnapshotDto = NodeStatusSnapshotDto(
        id = testUuid(id),
        timestamp = timestamp,
        nodePublicKey = nodeKey,
        batteryMillivolts = battery,
        telemetryEntries = telemetry,
        neighborSnapshots = neighbors,
    )

    @Test
    fun timeRangeStartOffsets() {
        assertEquals(now - 7 * day, HistoryTimeRange.WEEK.startEpochSeconds(now))
        assertEquals(now - 30 * day, HistoryTimeRange.MONTH.startEpochSeconds(now))
        assertEquals(now - 90 * day, HistoryTimeRange.THREE_MONTHS.startEpochSeconds(now))
        assertNull(HistoryTimeRange.ALL.startEpochSeconds(now))
        assertEquals(HistoryTimeRange.MONTH, HistoryTimeRange.DEFAULT)
    }

    @Test
    fun timeRangeFilterKeepsOnlyInWindow() {
        val snapshots = listOf(
            snapshot(1, now - 100 * day),
            snapshot(2, now - 20 * day),
            snapshot(3, now - 2 * day),
        )
        assertEquals(listOf(testUuid(3)), HistoryTimeRange.WEEK.filter(snapshots, now).map { it.id })
        assertEquals(
            listOf(testUuid(2), testUuid(3)),
            HistoryTimeRange.MONTH.filter(snapshots, now).map { it.id },
        )
        assertEquals(3, HistoryTimeRange.ALL.filter(snapshots, now).size)
    }

    @Test
    fun channelGroupsSortChannelsAndPutVoltageFirst() {
        val snapshots = listOf(
            snapshot(
                1,
                now,
                telemetry = listOf(
                    TelemetrySnapshotEntry(channel = 2, sensorType = LPPSensorType.HUMIDITY, value = 55.0),
                    TelemetrySnapshotEntry(channel = 1, sensorType = LPPSensorType.TEMPERATURE, value = 21.0),
                    TelemetrySnapshotEntry(channel = 1, sensorType = LPPSensorType.VOLTAGE, value = 4.0),
                ),
            ),
        )
        val groups = ChannelGroup.groups(snapshots)
        assertEquals(listOf(1, 2), groups.map { it.channel })
        assertEquals(listOf("Voltage", "Temperature"), groups[0].charts.map { it.title })
    }

    @Test
    fun channelGroupsConvertValuesForImperial() {
        val snapshots = listOf(
            snapshot(
                1,
                now,
                telemetry = listOf(
                    TelemetrySnapshotEntry(channel = 1, sensorType = LPPSensorType.TEMPERATURE, value = 25.0),
                ),
            ),
        )
        val metric = ChannelGroup.groups(snapshots, MeasurementSystem.METRIC)
        assertEquals(25.0, metric[0].charts[0].points[0].value)

        val imperial = ChannelGroup.groups(snapshots, MeasurementSystem.IMPERIAL)
        assertEquals(77.0, imperial[0].charts[0].points[0].value, 0.0001)

        val unitedKingdom = ChannelGroup.groups(snapshots, TelemetryLocale("en", "GB"))
        assertEquals(25.0, unitedKingdom[0].charts[0].points[0].value)
        val unitedStates = ChannelGroup.groups(snapshots, TelemetryLocale("en", "US"))
        assertEquals(77.0, unitedStates[0].charts[0].points[0].value, 0.0001)
    }

    @Test
    fun secondTemperaturePerSnapshotUsesSeparateMcuSeries() {
        val snapshots = listOf(1, 2).map { id ->
            snapshot(
                id,
                now + id,
                telemetry = listOf(
                    TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 20.0 + id),
                    TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 30.0 + id, isMcuTemperature = true),
                ),
            )
        }
        val charts = ChannelGroup.groups(snapshots).single().charts.associateBy { it.key }
        assertEquals(listOf(21.0, 22.0), charts.getValue("1-Temperature").points.map { it.value })
        assertEquals(listOf(31.0, 32.0), charts.getValue("1-Temperature-mcu").points.map { it.value })
        assertEquals(LPPSensorType.TEMPERATURE, charts.getValue("1-Temperature-mcu").sensorType)
    }

    @Test
    fun aLaterSnapshotsFirstTemperatureStaysOnTheTemperatureChart() {
        val snapshots = listOf(
            snapshot(1, now, telemetry = listOf(TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 21.0))),
            snapshot(2, now + 1, telemetry = listOf(TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 22.0))),
        )
        val charts = ChannelGroup.groups(snapshots).single().charts

        assertEquals(1, charts.size)
        assertEquals("Temperature", charts[0].title)
        assertEquals("1-Temperature", charts[0].key)
        assertEquals(listOf(21.0, 22.0), charts[0].points.map { it.value })
    }

    @Test
    fun oneTemperatureOnChannelOneStaysOneTemperatureChart() {
        val snapshots = listOf(
            snapshot(1, now, telemetry = listOf(TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 21.0))),
        )
        val groups = ChannelGroup.groups(snapshots)

        assertEquals(1, groups.size)
        val charts = groups.single().charts
        assertEquals(1, charts.size)
        assertEquals("Temperature", charts[0].title)
        assertEquals("1-Temperature", charts[0].key)
        assertEquals(listOf(21.0), charts[0].points.map { it.value })
    }

    @Test
    fun oneSnapshotWithTwoTemperaturesSplitsTemperatureAndMcu() {
        val snapshots = listOf(
            snapshot(
                1,
                now,
                telemetry = listOf(
                    TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 21.0),
                    TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 38.0, isMcuTemperature = true),
                ),
            ),
        )
        val charts = ChannelGroup.groups(snapshots).single().charts

        assertEquals(2, charts.size)
        val ambient = charts.single { !it.isMcuTemperature }
        val mcu = charts.single { it.isMcuTemperature }
        assertEquals("Temperature", ambient.title)
        assertEquals(listOf(21.0), ambient.points.map { it.value })
        assertEquals(listOf(38.0), mcu.points.map { it.value })
    }

    @Test
    fun packetTypeCountersAloneSurfaceTheRadioHistorySection() {
        val countersOnly = NodeStatusSnapshotDto(
            id = testUuid(1),
            timestamp = now,
            nodePublicKey = nodeKey,
            sentDirect = 100,
            sentFlood = 200,
            receivedDirect = 300,
            receivedFlood = 400,
            directDuplicates = 11,
            floodDuplicates = 22,
        )

        assertNull(countersOnly.batteryMillivolts)
        assertNull(countersOnly.lastSNR)
        assertNull(countersOnly.lastRSSI)
        assertNull(countersOnly.noiseFloor)
        assertNull(countersOnly.packetsSent)
        assertNull(countersOnly.packetsReceived)
        assertNull(countersOnly.receiveErrors)
        assertNull(countersOnly.postedCount)
        assertNull(countersOnly.postPushCount)
        assertTrue(TelemetryOverview.hasRadioData(listOf(countersOnly)))
    }

    @Test
    fun aChannelZeroVoltageReadingStaysInTheHistoryGroups() {
        val snapshots = listOf(
            snapshot(
                1,
                now,
                telemetry = listOf(
                    TelemetrySnapshotEntry(channel = 0, sensorType = LPPSensorType.VOLTAGE, value = 3.8),
                ),
            ),
        )
        val groups = ChannelGroup.groups(snapshots)

        assertEquals(1, groups.size)
        assertEquals(0, groups[0].channel)
        val charts = groups[0].charts
        assertEquals(1, charts.size)
        assertEquals("Voltage", charts[0].title)
        assertEquals("0-Voltage", charts[0].key)
        assertEquals(listOf(3.8), charts[0].points.map { it.value })
    }

    @Test
    fun samePriorityHistoryChartsSortByTitle() {
        val snapshots = listOf(
            snapshot(
                1,
                now,
                telemetry = listOf(
                    TelemetrySnapshotEntry(channel = 1, sensorType = LPPSensorType.TEMPERATURE, value = 21.0),
                    TelemetrySnapshotEntry(channel = 1, sensorType = LPPSensorType.HUMIDITY, value = 55.0),
                ),
            ),
        )
        val charts = ChannelGroup.groups(snapshots).single().charts

        assertEquals(listOf(1, 1), charts.map { it.sensorType?.chartSortPriority })
        assertEquals(listOf("Humidity", "Temperature"), charts.map { it.title })
    }

    @Test
    fun overviewPresenceChecks() {
        val radio = listOf(snapshot(1, now, battery = 3900))
        val telemetry = listOf(
            snapshot(2, now, telemetry = listOf(TelemetrySnapshotEntry(1, LPPSensorType.VOLTAGE, 4.0))),
        )
        val neighbors = listOf(
            snapshot(3, now, neighbors = listOf(NeighborSnapshotEntry(testPublicKey(1).copyOf(6), 5.0, 10))),
        )
        val empty = listOf(snapshot(4, now))

        assertTrue(TelemetryOverview.hasRadioData(radio))
        assertTrue(TelemetryOverview.hasTelemetryData(telemetry))
        assertTrue(TelemetryOverview.hasNeighborData(neighbors))
        assertFalse(TelemetryOverview.hasRadioData(empty))
        assertFalse(TelemetryOverview.hasTelemetryData(empty))
        assertFalse(TelemetryOverview.hasNeighborData(empty))
    }

    @Test
    fun chatSavedHistoryHidesNeighborsEvenWhenSnapshotsCarrySnr() {
        assertFalse(TelemetryOverview.showsNeighborCharts(showNeighbors = false, hasNeighborData = true))
        assertFalse(TelemetryOverview.showsNeighborsNotCaptured(showNeighbors = false, hasNeighborData = false))
        assertTrue(TelemetryOverview.showsNeighborCharts(showNeighbors = true, hasNeighborData = true))
        assertTrue(TelemetryOverview.showsNeighborsNotCaptured(showNeighbors = true, hasNeighborData = false))
    }

    @Test
    fun emptyTelemetryProducesNoChannelGroups() {
        assertTrue(ChannelGroup.groups(listOf(snapshot(1, now))).isEmpty())
        assertTrue(ChannelGroup.groups(emptyList<NodeStatusSnapshotDto>()).isEmpty())
    }

    @Test
    fun soleMcuTemperatureEntryBuildsMcuSeries() {
        val snapshots = listOf(
            snapshot(
                1,
                now,
                telemetry = listOf(
                    TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 41.5, isMcuTemperature = true),
                ),
            ),
        )
        val chart = ChannelGroup.groups(snapshots).single().charts.single()
        assertTrue(chart.isMcuTemperature)
        assertEquals("1-Temperature-mcu", chart.key)
        assertEquals(LPPSensorType.TEMPERATURE, chart.sensorType)
        assertEquals(listOf(41.5), chart.points.map { it.value })
    }
}
