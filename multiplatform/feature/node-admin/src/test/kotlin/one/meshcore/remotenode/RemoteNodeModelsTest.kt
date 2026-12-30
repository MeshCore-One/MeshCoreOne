package one.meshcore.remotenode

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LPPSensorTypeTest {
    @Test
    fun fromNameMatchesPersistedWireNames() {
        assertEquals(LPPSensorType.VOLTAGE, LPPSensorType.fromName("Voltage"))
        assertEquals(LPPSensorType.BAROMETER, LPPSensorType.fromName("Pressure"))
        assertEquals(LPPSensorType.GENERIC_SENSOR, LPPSensorType.fromName("Sensor"))
        assertEquals(LPPSensorType.UNIX_TIME, LPPSensorType.fromName("Time"))
        assertNull(LPPSensorType.fromName("Nonexistent"))
    }

    @Test
    fun unitsAndSortPriority() {
        assertEquals("V", LPPSensorType.VOLTAGE.unit)
        assertEquals("hPa", LPPSensorType.BAROMETER.unit)
        assertEquals("°C", LPPSensorType.TEMPERATURE.unit)
        assertEquals(0, LPPSensorType.VOLTAGE.chartSortPriority)
        assertEquals(1, LPPSensorType.TEMPERATURE.chartSortPriority)
    }

    @Test
    fun metricSystemLeavesValuesUnchanged() {
        assertEquals(25.0, LPPSensorType.TEMPERATURE.convertedValue(25.0, MeasurementSystem.METRIC))
        assertEquals(1013.25, LPPSensorType.BAROMETER.convertedValue(1013.25, MeasurementSystem.METRIC))
        assertEquals("°C", LPPSensorType.TEMPERATURE.localizedUnitSymbol(MeasurementSystem.METRIC))
    }

    @Test
    fun imperialConvertsLocaleSensitiveTypes() {
        assertEquals(77.0, LPPSensorType.TEMPERATURE.convertedValue(25.0, MeasurementSystem.IMPERIAL), 0.0001)
        assertEquals(
            29.9214,
            LPPSensorType.BAROMETER.convertedValue(1013.25, MeasurementSystem.IMPERIAL),
            0.001,
        )
        assertEquals(328.0839, LPPSensorType.ALTITUDE.convertedValue(100.0, MeasurementSystem.IMPERIAL), 0.001)
        assertEquals(3280.8399, LPPSensorType.DISTANCE.convertedValue(1000.0, MeasurementSystem.IMPERIAL), 0.001)
        assertEquals("°F", LPPSensorType.TEMPERATURE.localizedUnitSymbol(MeasurementSystem.IMPERIAL))
        assertEquals("inHg", LPPSensorType.BAROMETER.localizedUnitSymbol(MeasurementSystem.IMPERIAL))
        assertEquals("ft", LPPSensorType.ALTITUDE.localizedUnitSymbol(MeasurementSystem.IMPERIAL))
    }

    @Test
    fun imperialLeavesNonLocaleSensitiveTypesUnchanged() {
        assertEquals(3.85, LPPSensorType.VOLTAGE.convertedValue(3.85, MeasurementSystem.IMPERIAL))
        assertEquals("V", LPPSensorType.VOLTAGE.localizedUnitSymbol(MeasurementSystem.IMPERIAL))
    }

    @Test
    fun convertedFractionLengthMatchesSwift() {
        assertEquals(1, LPPSensorType.TEMPERATURE.convertedFractionLength(MeasurementSystem.METRIC))
        assertEquals(3, LPPSensorType.DISTANCE.convertedFractionLength(MeasurementSystem.METRIC))
        assertEquals(0, LPPSensorType.ALTITUDE.convertedFractionLength(MeasurementSystem.IMPERIAL))
        assertEquals(2, LPPSensorType.BAROMETER.convertedFractionLength(MeasurementSystem.IMPERIAL))
    }

    @Test
    fun forLocaleRegionMatchesMapScaleSplit() {
        assertEquals(MeasurementSystem.IMPERIAL, MeasurementSystem.forLocaleRegion("US"))
        assertEquals(MeasurementSystem.IMPERIAL, MeasurementSystem.forLocaleRegion("GB"))
        assertEquals(MeasurementSystem.METRIC, MeasurementSystem.forLocaleRegion("DE"))
        assertEquals(MeasurementSystem.METRIC, MeasurementSystem.forLocaleRegion(""))
    }
}

class NodeLocationFixTest {
    private fun gps(lat: Double, lon: Double, alt: Double): LPPDataPoint =
        LPPDataPoint(channel = 1, type = LPPSensorType.GPS, value = LPPValue.Gps(lat, lon, alt))

    @Test
    fun primaryFixIsFirstValidGpsPoint() {
        val points = listOf(
            LPPDataPoint(channel = 1, type = LPPSensorType.TEMPERATURE, value = LPPValue.FloatValue(21.5)),
            gps(37.7749, -122.4194, 30.0),
        )
        val fix = NodeLocationFix.primaryFix(points)
        assertEquals(37.7749, fix?.latitude)
        assertEquals(-122.4194, fix?.longitude)
        assertEquals(30.0, fix?.altitude)
    }

    @Test
    fun nullIslandFixIsDropped() {
        assertNull(NodeLocationFix.primaryFix(listOf(gps(0.0, 0.0, 0.0))))
    }

    @Test
    fun outOfRangeFixIsDropped() {
        assertNull(NodeLocationFix.primaryFix(listOf(gps(999.0, 999.0, 0.0))))
    }

    @Test
    fun implausibleAltitudeDropsToNullButKeepsCoordinate() {
        val fix = NodeLocationFix.primaryFix(listOf(gps(37.0, -122.0, 99_999.0)))
        assertEquals(37.0, fix?.latitude)
        assertNull(fix?.altitude)
    }

    @Test
    fun noGpsPointYieldsNoFix() {
        val points =
            listOf(LPPDataPoint(channel = 1, type = LPPSensorType.TEMPERATURE, value = LPPValue.FloatValue(1.0)))
        assertNull(NodeLocationFix.primaryFix(points))
    }
}

class NodeSettingsSequentialCommandsTest {
    @Test
    fun identityPrefetchPopulatesTheNameBeforeTheOptionalQuery() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { command ->
                when (command) {
                    "get lat" -> "1.0"
                    "get lon" -> "2.0"
                    else -> error("Unexpected command: $command")
                }
            }
        }
        val controller = node(sender)
        var prefetches = 0
        controller.onPreFetchNodeInfo = {
            prefetches++
            controller.setNodeInfo(firmwareVersion = null, name = "Cached", ownerInfo = null)
        }

        controller.fetchIdentity()
        controller.fetchIdentity()

        assertEquals(1, prefetches)
        assertContentEquals(listOf("get lat", "get lon", "get lat", "get lon"), sender.sent)
        assertEquals("Cached", controller.name)
        assertEquals("Cached", controller.originalName)
        assertEquals(1.0, controller.latitude)
        assertEquals(2.0, controller.longitude)
        assertFalse(controller.identitySettingsModified)
        assertFalse(controller.identityError)
    }

    @Test
    fun devicePrefetchPopulatesTheVersionBeforeTheOptionalQuery() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { command -> error("Unexpected command: $command") }
        }
        var clockCalls = 0
        val controller = node(sender) {
            clockCalls++
            RemoteClockReading(CLOCK_REPLY, CLOCK_EPOCH_SECONDS)
        }
        var prefetches = 0
        controller.onPreFetchNodeInfo = {
            prefetches++
            controller.setNodeInfo(firmwareVersion = "1.2.3", name = null, ownerInfo = null)
        }

        controller.fetchDeviceInfo()
        controller.fetchDeviceInfo()

        assertEquals(1, prefetches)
        assertEquals(2, clockCalls)
        assertTrue(sender.sent.isEmpty())
        assertEquals("1.2.3", controller.firmwareVersion)
        assertEquals(CLOCK_REPLY, controller.deviceTimeUtcString)
        assertTrue(controller.deviceInfoLoaded)
        assertFalse(controller.deviceInfoError)
    }

    @Test
    fun identityFetchContinuesAfterTheNameTimesOut() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { command ->
                when (command) {
                    "get name" -> throw RemoteNodeError.Timeout
                    "get lat" -> "1.0"
                    "get lon" -> "2.0"
                    else -> error("Unexpected command: $command")
                }
            }
        }
        val controller = node(sender)

        controller.fetchIdentity()

        assertContentEquals(listOf("get name", "get lat", "get lon"), sender.sent)
        assertEquals(null, controller.name)
        assertEquals(1.0, controller.originalLatitude)
        assertEquals(2.0, controller.originalLongitude)
        assertTrue(controller.identityError)
        assertFalse(controller.identitySettingsModified)
    }

    @Test
    fun deviceFetchContinuesAfterTheVersionTimesOut() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { command ->
                when (command) {
                    "ver" -> throw RemoteNodeError.Timeout
                    else -> error("Unexpected command: $command")
                }
            }
        }
        val controller = node(sender) { RemoteClockReading(CLOCK_REPLY, CLOCK_EPOCH_SECONDS) }

        controller.fetchDeviceInfo()

        assertContentEquals(listOf("ver"), sender.sent)
        assertEquals(null, controller.firmwareVersion)
        assertEquals(CLOCK_REPLY, controller.deviceTimeUtcString)
        assertTrue(controller.deviceInfoLoaded)
        assertTrue(controller.deviceInfoError)
    }

    @Test
    fun repeaterFetchContinuesAfterRepeatModeTimesOut() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { command ->
                when (command) {
                    "get repeat" -> throw RemoteNodeError.Timeout
                    "get advert.interval" -> "120"
                    "get flood.advert.interval" -> "24"
                    "get flood.max" -> "3"
                    else -> error("Unexpected command: $command")
                }
            }
        }
        val controller = repeater(sender)

        controller.fetchBehaviorSettings()

        assertContentEquals(
            listOf("get repeat", "get advert.interval", "get flood.advert.interval", "get flood.max"),
            sender.sent,
        )
        assertEquals(null, controller.repeaterEnabled)
        assertEquals(120, controller.advertIntervalMinutes)
        assertEquals(24, controller.floodAdvertIntervalHours)
        assertEquals(3, controller.floodMaxHops)
        assertTrue(controller.behaviorError)
        assertFalse(controller.behaviorSettingsModified)
    }

    @Test
    fun repeaterPartialApplyRetriesOnlyTheRejectedRepeatMode() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { command -> if (command == "set repeat off") "ERROR" else "OK" }
        }
        val controller = editedRepeater(sender)

        assertIs<SettingsApplyResult.PartialFailure>(controller.applyBehaviorSettings())

        assertContentEquals(
            listOf("set repeat off", "set advert.interval 60", "set flood.advert.interval 24", "set flood.max 3"),
            sender.sent,
        )
        assertTrue(controller.behaviorSettingsModified)
        sender.sent.clear()
        sender.respond = { "OK" }

        assertIs<SettingsApplyResult.Applied>(controller.applyBehaviorSettings())

        assertContentEquals(listOf("set repeat off"), sender.sent)
        assertFalse(controller.behaviorSettingsModified)
    }

    @Test
    fun repeaterTransportFailureStopsBeforeTheIntervalWrites() = runTest {
        val failure = RemoteNodeError.SendFailed("radio unavailable")
        val sender = ScriptedCliSender().apply { respond = { throw failure } }
        val controller = editedRepeater(sender)

        val result = assertIs<SettingsApplyResult.TransportError>(controller.applyBehaviorSettings())

        assertSame(failure, result.error)
        assertContentEquals(listOf("set repeat off"), sender.sent)
        assertTrue(controller.behaviorSettingsModified)
    }

    private fun node(
        sender: ScriptedCliSender,
        fetchClock: suspend () -> RemoteClockReading = { RemoteClockReading(CLOCK_REPLY, CLOCK_EPOCH_SECONDS) },
    ) = NodeSettingsController(
        sender.send,
        sender.send,
        NodeAdminActions(
            fetchClock = fetchClock,
            syncClock = { RemoteClockSyncOutcome.Synced(null) },
            forceAdvert = { RemoteAdvertOutcome.Sent },
            changeAdminPassword = {},
            reboot = {},
        ),
    )

    private fun repeater(sender: ScriptedCliSender) = RepeaterSettingsController(
        node(sender),
        sender.send,
        RepeaterRegionActions(
            fetchRegions = { emptyList() },
            fetchDefaultScope = { RegionDefaultScope.Cleared },
            setRegionFlood = { _, _ -> RegionMutationResult(false) },
            setDefaultScope = { name -> name?.let(RegionDefaultScope::Named) ?: RegionDefaultScope.Cleared },
            putRegion = { _, _ -> RegionMutationResult(false) },
            removeRegion = { _, _ -> RegionRemoveResult.Removed(false) },
            saveRegions = { RegionMutationResult(true) },
        ),
    )

    private fun editedRepeater(sender: ScriptedCliSender) = repeater(sender).apply {
        repeaterEnabled = false
        advertIntervalMinutes = 60
        floodAdvertIntervalHours = 24
        floodMaxHops = 3
    }

    private companion object {
        const val CLOCK_REPLY = "06:40 - 18/4/2025 UTC"
        const val CLOCK_EPOCH_SECONDS = 1_744_958_400L
    }
}
