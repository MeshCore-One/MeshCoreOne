package one.meshcore.map

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import one.meshcore.remotenode.LocalizedLengthSymbols
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapFilterStorageTest {
    @Test
    fun legacyPreferencesAndNullKeysKeepTheirExistingWhoSelections() {
        val raw = """{"favoritesOnly":true,"showChat":false,"lastHeard":null,"hops":null} """
        val state = assertNotNull(MapFilterState.fromStorageString(raw))
        assertTrue(state.favoritesOnly)
        assertFalse(state.showChat)
        assertEquals(MapLastHeardRange.ANY, state.lastHeard)
        assertEquals(MapHopRange.ANY, state.hops)
        assertTrue(assertNotNull(MapFilterState.fromStorageString("{\"showChat\":null}")).showChat)
    }

    @Test
    fun legacyRowWithoutAdvancedKeysKeepsRangesAtAny() {
        val legacy =
            """{"favoritesOnly":false,"showDiscovered":true,""" +
                """"showChat":true,"showRepeater":false,"showRoom":true}"""
        val decoded = assertNotNull(MapFilterState.fromStorageString(legacy))
        assertTrue(decoded.showDiscovered)
        assertFalse(decoded.showRepeater)
        assertEquals(MapLastHeardRange.ANY, decoded.lastHeard)
        assertEquals(MapHopRange.ANY, decoded.hops)
    }

    @Test
    fun emptyJsonObjectDecodesToStructDefaults() {
        val decoded = assertNotNull(MapFilterState.fromStorageString("{}"))
        assertEquals(MapFilterState(), decoded)
    }

    @Test
    fun invalidNestedValuesKeepFavoritesAndAnyRanges() {
        val raw = """{"favoritesOnly":true,"lastHeard":"bogus","hops":{"min":"x"}}"""
        val decoded = assertNotNull(MapFilterState.fromStorageString(raw))
        assertTrue(decoded.favoritesOnly)
        assertEquals(MapLastHeardRange.ANY, decoded.lastHeard)
        assertEquals(MapHopRange.ANY, decoded.hops)
    }

    @Test
    fun advancedJsonRoundTripKeepsDiscoveredAndRanges() {
        val original = MapFilterState(
            showDiscovered = true,
            lastHeard = MapLastHeardRange(
                MapDuration(30, MapDurationUnit.MINUTES),
                MapDuration(2, MapDurationUnit.DAYS),
            ),
            hops = MapHopRange(6, 10),
        )
        val decoded = assertNotNull(MapFilterState.fromStorageString(original.toStorageString()))
        assertEquals(original, decoded)
    }

    @Test
    fun malformedRangesAndIndividualBoundsDoNotDiscardOtherSelections() {
        val first = assertNotNull(
            MapFilterState.fromStorageString(
                """{"showRoom":false,"lastHeard":[],"hops":{"min":"1","max":2}}""",
            ),
        )
        assertFalse(first.showRoom)
        assertEquals(MapLastHeardRange.ANY, first.lastHeard)
        assertEquals(MapHopRange(max = 2), first.hops)
        val second = assertNotNull(
            MapFilterState.fromStorageString(
                """{"lastHeard":{"minAge":{"value":"1","unit":"hours"},"maxAge":{"value":2,"unit":"days"}},"hops":false}""",
            ),
        )
        assertNull(second.lastHeard.minAge)
        assertEquals(MapDuration(2, MapDurationUnit.DAYS), second.lastHeard.maxAge)
        assertEquals(MapHopRange.ANY, second.hops)
    }

    @Test
    fun validSwiftLongIntegersClampBeforeNarrowing() {
        val state = assertNotNull(
            MapFilterState.fromStorageString(
                """{"lastHeard":{"maxAge":{"value":2147483648,"unit":"minutes"}},"hops":{"min":-2147483649,"max":2147483648}}""",
            ),
        )
        assertEquals(MapDuration(9_999, MapDurationUnit.MINUTES), state.lastHeard.maxAge)
        assertEquals(MapHopRange.ANY, state.hops)
    }

    @Test
    fun integralDecimalAndExponentNumbersDecodeLikeSwift() {
        val state = assertNotNull(
            MapFilterState.fromStorageString(
                """{"lastHeard":{"maxAge":{"value":1e0,"unit":"hours"}},"hops":{"min":1.0,"max":2.0}}""",
            ),
        )
        assertEquals(MapDuration(1, MapDurationUnit.HOURS), state.lastHeard.maxAge)
        assertEquals(MapHopRange(1, 2), state.hops)
        val negative = assertNotNull(
            MapFilterState.fromStorageString(
                """{"lastHeard":{"maxAge":{"value":-9223372036854775807.0,"unit":"hours"}}}""",
            ),
        )
        assertEquals(MapDuration(1, MapDurationUnit.HOURS), negative.lastHeard.maxAge)
    }

    @Test
    fun malformedWhoBooleansStillRejectTheWholePreference() {
        for (value in listOf("\"true\"", "1", "[]", "{}")) {
            assertNull(MapFilterState.fromStorageString("""{"showDiscovered":$value,"hops":{"max":2}}"""))
        }
    }

    @Test
    fun rangesRoundTripWithSwiftKeysAndOmittedOptionalBounds() {
        val state = MapFilterState(
            showDiscovered = true,
            lastHeard = MapLastHeardRange(
                MapDuration(15, MapDurationUnit.MINUTES),
                MapDuration(1, MapDurationUnit.DAYS),
            ),
            hops = MapHopRange(1, 3),
        )
        assertEquals(state, MapFilterState.fromStorageString(state.toStorageString()))
        val any = Json.parseToJsonElement(MapFilterState().toStorageString()).jsonObject
        assertTrue(any.getValue("lastHeard").jsonObject.isEmpty())
        assertEquals(setOf("min"), any.getValue("hops").jsonObject.keys)
    }
}

class MapLabelLocalizerTest {
    @Test
    fun recordedBasemapNameLayersUseTheAppLanguage() {
        for (style in listOf(LIBERTY, DARK)) {
            for (languageCode in APP_LANGUAGES) {
                assertRecordedStyle(style, languageCode)
            }
        }
    }

    @Test
    fun englishLeavesEveryRecordedTextExpressionUnchanged() {
        for (style in listOf(LIBERTY, DARK)) {
            for (layer in style.layers) {
                val parsed = layer.text?.let(::mapLabelTextFrom)
                assertEquals(parsed, localizedMapLabel(MAP_LABEL_SOURCE, parsed, "en"), layer.id)
                assertEquals(parsed, localizedMapLabel(MAP_LABEL_SOURCE, parsed, "en-US"), layer.id)
            }
        }
    }

    @Test
    fun radioNamesAndUnrecognizedBasemapExpressionsArePreserved() {
        val contact = mapLabelTextFrom(ENGLISH_FALLBACK)
        assertEquals(contact, localizedMapLabel(CONTACT_SOURCE, contact, "de"))
        val keyPath = MapLabelText.KeyPath(LOCAL_NAME)
        assertEquals(keyPath, localizedMapLabel(MAP_LABEL_SOURCE, keyPath, "de"))
        val shield = mapLabelTextFrom(ROAD_SHIELD)
        assertEquals(shield, localizedMapLabel(MAP_LABEL_SOURCE, shield, "de"))
        assertNull(localizedMapLabel(MAP_LABEL_SOURCE, null, "de"))
    }

    @Test
    fun directEnglishFallbackUsesTheLocalNameLast() {
        val fallback = mapLabelTextFrom(ENGLISH_FALLBACK)
        val french = MapLabelText.Coalesce(listOf(MapLabelText.Get("name:fr"), MapLabelText.Get(LOCAL_NAME)))
        assertEquals(french, localizedMapLabel(MAP_LABEL_SOURCE, fallback, "fr"))
        assertEquals(french, localizedMapLabel(MAP_LABEL_SOURCE, french, "fr"))
    }

    @Test
    fun localeTagsAskForTheOpenMapTilesNameField() {
        val fallback = mapLabelTextFrom(styleArray(ENGLISH_FALLBACK))
        assertEquals(expectedName("zh-Hans"), localizedMapLabel(MAP_LABEL_SOURCE, fallback, "zh-CN"))
        assertEquals(expectedName("zh-Hans"), localizedMapLabel(MAP_LABEL_SOURCE, fallback, "zh"))
        assertEquals(expectedName("zh-Hans"), localizedMapLabel(MAP_LABEL_SOURCE, fallback, "zh-Hans-CN"))
        assertEquals(expectedName("de"), localizedMapLabel(MAP_LABEL_SOURCE, fallback, "de-DE"))
        assertEquals(expectedName("zh-Hant"), localizedMapLabel(MAP_LABEL_SOURCE, fallback, "zh-TW"))
        assertEquals(fallback, localizedMapLabel(MAP_LABEL_SOURCE, fallback, " "))
    }

    private fun assertRecordedStyle(style: RecordedStyle, languageCode: String) {
        val expected = expectedName(languageCode)
        for (layer in style.layers) {
            val parsed = layer.text?.let(::mapLabelTextFrom)
            val localized = localizedMapLabel(MAP_LABEL_SOURCE, parsed, languageCode)
            val message = "${style.name}/${layer.id}/$languageCode"
            if (layer.id in style.nameLayerIds) {
                assertEquals(expected, localized, message)
            } else {
                assertEquals(parsed, localized, message)
            }
        }
    }

    private fun expectedName(languageCode: String): MapLabelText {
        val fields = when (languageCode) {
            "de" -> listOf("name:de", "name_de", LOCAL_NAME)
            "fr" -> listOf("name:fr", LOCAL_NAME)
            "zh-Hans" -> listOf("name:zh-Hans", LOCAL_NAME)
            "zh-Hant" -> listOf("name:zh-Hant", LOCAL_NAME)
            else -> error("no expected name for $languageCode")
        }
        return MapLabelText.Coalesce(fields.map { MapLabelText.Get(it) })
    }
}

private data class RecordedStyle(val name: String, val nameLayerIds: Set<String>, val layers: List<RecordedLayer>)

private data class RecordedLayer(val id: String, val text: Any?)

private fun nameLayer(id: String, separator: String) = RecordedLayer(id, bilingual(separator))

private fun shieldLayer(id: String) = RecordedLayer(id, ROAD_SHIELD)

private fun emptyLayer(id: String) = RecordedLayer(id, null)

private fun bilingual(separator: String): List<Any> = listOf(
    "case",
    listOf("has", "name:nonlatin"),
    listOf("concat", listOf("get", "name:latin"), separator, listOf("get", "name:nonlatin")),
    ENGLISH_FALLBACK,
)

private fun styleArray(value: Any?): Any? = when (value) {
    is List<*> -> value.map { styleArray(it) }.toTypedArray()
    else -> value
}

private val APP_LANGUAGES = listOf("de", "fr", "zh-Hans")

private const val CONTACT_SOURCE = "mc1-contacts"
private const val LOCAL_NAME = "name"
private const val SPACE = " "
private const val NEWLINE = "\n"

private val ENGLISH_FALLBACK: List<Any> = listOf("coalesce", listOf("get", "name_en"), listOf("get", LOCAL_NAME))

private val ROAD_SHIELD: List<Any> = listOf("to-string", listOf("get", "ref"))

private val LIBERTY = RecordedStyle(
    name = "liberty",
    nameLayerIds = setOf(
        "waterway_line_label",
        "water_name_point_label",
        "water_name_line_label",
        "poi_r20",
        "poi_r7",
        "poi_r1",
        "poi_transit",
        "highway-name-path",
        "highway-name-minor",
        "highway-name-major",
        "airport",
        "label_other",
        "label_village",
        "label_town",
        "label_state",
        "label_city",
        "label_city_capital",
        "label_country_3",
        "label_country_2",
        "label_country_1",
    ),
    layers = listOf(
        emptyLayer("road_one_way_arrow"),
        emptyLayer("road_one_way_arrow_opposite"),
        nameLayer("waterway_line_label", SPACE),
        nameLayer("water_name_point_label", NEWLINE),
        nameLayer("water_name_line_label", SPACE),
        nameLayer("poi_r20", NEWLINE),
        nameLayer("poi_r7", NEWLINE),
        nameLayer("poi_r1", NEWLINE),
        nameLayer("poi_transit", NEWLINE),
        nameLayer("highway-name-path", SPACE),
        nameLayer("highway-name-minor", SPACE),
        nameLayer("highway-name-major", SPACE),
        shieldLayer("highway-shield-non-us"),
        shieldLayer("highway-shield-us-interstate"),
        shieldLayer("road_shield_us"),
        nameLayer("airport", NEWLINE),
        nameLayer("label_other", NEWLINE),
        nameLayer("label_village", NEWLINE),
        nameLayer("label_town", NEWLINE),
        nameLayer("label_state", NEWLINE),
        nameLayer("label_city", NEWLINE),
        nameLayer("label_city_capital", NEWLINE),
        nameLayer("label_country_3", NEWLINE),
        nameLayer("label_country_2", NEWLINE),
        nameLayer("label_country_1", NEWLINE),
    ),
)

private val DARK = RecordedStyle(
    name = "dark",
    nameLayerIds = setOf(
        "water_name",
        "highway_name_other",
        "place_other",
        "place_suburb",
        "place_village",
        "place_town",
        "place_city",
        "place_city_large",
        "place_state",
        "place_country_other",
        "place_country_minor",
        "place_country_major",
    ),
    layers = listOf(
        nameLayer("water_name", NEWLINE),
        emptyLayer("road_oneway"),
        emptyLayer("road_oneway_opposite"),
        nameLayer("highway_name_other", SPACE),
        shieldLayer("highway_name_motorway"),
        nameLayer("place_other", NEWLINE),
        nameLayer("place_suburb", NEWLINE),
        nameLayer("place_village", NEWLINE),
        nameLayer("place_town", NEWLINE),
        nameLayer("place_city", NEWLINE),
        nameLayer("place_city_large", NEWLINE),
        nameLayer("place_state", NEWLINE),
        nameLayer("place_country_other", NEWLINE),
        nameLayer("place_country_minor", NEWLINE),
        nameLayer("place_country_major", NEWLINE),
    ),
)

class MapLineSnrTest {
    @Test
    fun snrQualityAppliesTheDbThresholds() {
        assertEquals(SnrQuality.EXCELLENT, snrQuality(6.1))
        assertEquals(SnrQuality.GOOD, snrQuality(6.0))
        assertEquals(SnrQuality.GOOD, snrQuality(0.1))
        assertEquals(SnrQuality.FAIR, snrQuality(0.0))
        assertEquals(SnrQuality.FAIR, snrQuality(-5.9))
        assertEquals(SnrQuality.POOR, snrQuality(-6.0))
        assertEquals(SnrQuality.POOR, snrQuality(-20.0))
        assertEquals(SnrQuality.UNKNOWN, snrQuality(null))
    }

    @Test
    fun lineStyleForSnrCollapsesExcellentAndGoodToTraceGood() {
        assertEquals(LineStyle.TRACE_GOOD, lineStyleForSnr(10.0))
        assertEquals(LineStyle.TRACE_GOOD, lineStyleForSnr(3.0))
        assertEquals(LineStyle.TRACE_MEDIUM, lineStyleForSnr(-3.0))
        assertEquals(LineStyle.TRACE_WEAK, lineStyleForSnr(-10.0))
        assertEquals(LineStyle.TRACE_UNTRACED, lineStyleForSnr(null))
    }

    @Test
    fun lineStyleForSnrKeepsTheBoundaryThresholds() {
        assertEquals(LineStyle.TRACE_GOOD, lineStyleForSnr(7.0))
        assertEquals(LineStyle.TRACE_MEDIUM, lineStyleForSnr(0.0))
        assertEquals(LineStyle.TRACE_WEAK, lineStyleForSnr(-6.0))
    }

    @Test
    fun midpointAveragesCoordinatesWithinAHemisphere() {
        val mid = snrBadgeMidpoint(LatLng(10.0, 20.0), LatLng(30.0, 60.0))

        assertEquals(20.0, mid.latitude)
        assertEquals(40.0, mid.longitude)
    }

    @Test
    fun midpointStraddlingTheAntimeridianLandsBetweenTheNodes() {
        val mid = snrBadgeMidpoint(LatLng(0.0, 170.0), LatLng(0.0, -170.0))

        assertEquals(0.0, mid.latitude)
        assertEquals(180.0, mid.longitude)
    }

    @Test
    fun snrBadgeTextComposesSeparatorAndUnit() {
        val formatter = object : SnrBadgeFormatter {
            override fun formatDistance(meters: Double) = "1.2 km"
            override fun formatSnr(snr: Double) = "-3.0"
            override val snrUnit = "dB"
        }

        assertEquals("1.2 km, -3.0 dB", snrBadgeText(distanceMeters = 1200.0, snr = -3.0, formatter = formatter))
    }

    @Test
    fun snrBadgeBuildsANonClusterableBadgePinAtTheMidpoint() {
        val formatter = object : SnrBadgeFormatter {
            override fun formatDistance(meters: Double) = "d"
            override fun formatSnr(snr: Double) = "s"
            override val snrUnit = "dB"
        }

        val badge = snrBadge("id-1", LatLng(0.0, 10.0), LatLng(0.0, 30.0), snr = 1.0, formatter = formatter)

        assertEquals("id-1", badge.id)
        assertEquals(PinStyle.BADGE, badge.pinStyle)
        assertEquals(false, badge.isClusterable)
        assertEquals(LatLng(0.0, 20.0), badge.coordinate)
        assertEquals("d, s dB", badge.badgeText)
    }

    @Test
    fun snrBadgeOnTheAntimeridianLandsNearTheDateLine() {
        val formatter = object : SnrBadgeFormatter {
            override fun formatDistance(meters: Double) = "d"
            override fun formatSnr(snr: Double) = "s"
            override val snrUnit = "dB"
        }
        val badge = snrBadge(
            "date-line",
            LatLng(ANTIMERIDIAN_LATITUDE, WEST_OF_DATE_LINE),
            LatLng(ANTIMERIDIAN_LATITUDE, EAST_OF_DATE_LINE),
            snr = BADGE_SNR,
            formatter = formatter,
        )
        val distanceFromDateLine = abs(abs(badge.coordinate.longitude) - DATE_LINE_LONGITUDE)

        assertEquals(ANTIMERIDIAN_LATITUDE, badge.coordinate.latitude)
        assertTrue(distanceFromDateLine < DATE_LINE_TOLERANCE)
    }
}

private const val ANTIMERIDIAN_LATITUDE = 0.0
private const val WEST_OF_DATE_LINE = 179.0
private const val EAST_OF_DATE_LINE = -179.0
private const val DATE_LINE_LONGITUDE = 180.0
private const val DATE_LINE_TOLERANCE = 0.0001
private const val BADGE_SNR = -3.0

class MapPinIconTest {
    @Test
    fun badgePointResolvesASpriteSoItNeverFallsBackToAPlainCircle() {
        val icon = mapPinIconName(PinStyle.BADGE, hopIndex = null)
        assertNotEquals(MapPinIcon.NONE, icon, "a badge point must resolve a sprite, not the plain circle")
        assertEquals(MapPinIcon.BADGE, icon)
    }

    @Test
    fun hopPinsCarryTheirOrdinalInTheSpriteName() {
        assertEquals("${MapPinIcon.REPEATER_HOP_PREFIX}1", mapPinIconName(PinStyle.REPEATER_HOP, hopIndex = 1))
        assertEquals("${MapPinIcon.REPEATER_HOP_PREFIX}7", mapPinIconName(PinStyle.REPEATER_HOP, hopIndex = 7))
        assertNotEquals(
            mapPinIconName(PinStyle.REPEATER_HOP, hopIndex = 2),
            mapPinIconName(PinStyle.REPEATER_HOP, hopIndex = 3),
            "consecutive hops must not share a sprite, or route order is unreadable",
        )
    }

    @Test
    fun pathEndpointsCarryTheirOrdinalOnTheRingSprite() {
        assertEquals(
            "${MapPinIcon.REPEATER_RING_WHITE_HOP_PREFIX}4",
            mapPinIconName(PinStyle.REPEATER_RING_WHITE, hopIndex = 4),
        )
        assertEquals(
            MapPinIcon.REPEATER_RING_WHITE,
            mapPinIconName(PinStyle.REPEATER_RING_WHITE, hopIndex = null),
        )
    }

    @Test
    fun hopsClampToTheBadgeCapAndSkipNonPositiveOrdinals() {
        assertEquals(MapPinIcon.MAX_HOP_BADGE, mapPinHopBadge(PinStyle.REPEATER_HOP, MapPinIcon.MAX_HOP_BADGE + 5))
        assertEquals(
            "${MapPinIcon.REPEATER_HOP_PREFIX}${MapPinIcon.MAX_HOP_BADGE}",
            mapPinIconName(PinStyle.REPEATER_HOP, hopIndex = 900),
        )
        assertNull(mapPinHopBadge(PinStyle.REPEATER_HOP, hopIndex = 0))
        assertEquals(MapPinIcon.REPEATER, mapPinIconName(PinStyle.REPEATER_HOP, hopIndex = 0))
    }

    @Test
    fun nodeKindsAndToolOverlaysKeepTheirExistingSprites() {
        assertEquals(MapPinIcon.CHAT, mapPinIconName(PinStyle.CONTACT_CHAT))
        assertEquals(MapPinIcon.REPEATER, mapPinIconName(PinStyle.CONTACT_REPEATER))
        assertEquals(MapPinIcon.ROOM, mapPinIconName(PinStyle.CONTACT_ROOM))
        assertEquals(MapPinIcon.DROPPED, mapPinIconName(PinStyle.DROPPED_PIN))
        assertNull(mapPinHopBadge(PinStyle.CONTACT_REPEATER, hopIndex = 3))
    }

    @Test
    fun lineOfSightOverlaysResolveLetteredSprites() {
        assertEquals(MapPinIcon.POINT_A, mapPinIconName(PinStyle.POINT_A))
        assertEquals(MapPinIcon.POINT_B, mapPinIconName(PinStyle.POINT_B))
        assertEquals(MapPinIcon.CROSSHAIR, mapPinIconName(PinStyle.CROSSHAIR))
        assertEquals(MapPinIcon.OBSTRUCTION, mapPinIconName(PinStyle.OBSTRUCTION))
        assertEquals(MapPinIcon.REPEATER_RING_BLUE, mapPinIconName(PinStyle.REPEATER_RING_BLUE))
        assertEquals(MapPinIcon.REPEATER_RING_GREEN, mapPinIconName(PinStyle.REPEATER_RING_GREEN))
        val overlayIcons = setOf(
            mapPinIconName(PinStyle.POINT_A),
            mapPinIconName(PinStyle.POINT_B),
            mapPinIconName(PinStyle.CROSSHAIR),
            mapPinIconName(PinStyle.OBSTRUCTION),
            mapPinIconName(PinStyle.REPEATER_RING_BLUE),
            mapPinIconName(PinStyle.REPEATER_RING_GREEN),
        )
        assertEquals(6, overlayIcons.size, "each LoS mark must own a sprite so A, B, R, X, and rings stay distinct")
        overlayIcons.forEach { icon ->
            assertNotEquals(MapPinIcon.NONE, icon)
            assertNotEquals(MapPinIcon.REPEATER, icon, "a LoS overlay must not borrow the bare repeater diamond")
        }
    }

    @Test
    fun locationFixesDrawTheirOwnRecencyGradedDots() {
        assertEquals("${MapPinIcon.LOCATION_FIX_PREFIX}0", mapPinIconName(PinStyle.LOCATION_FIX, hopIndex = 0))
        assertEquals("${MapPinIcon.LOCATION_FIX_PREFIX}4", mapPinIconName(PinStyle.LOCATION_FIX, hopIndex = 4))
        assertNotEquals(
            mapPinIconName(PinStyle.LOCATION_FIX, hopIndex = 0),
            mapPinIconName(PinStyle.LOCATION_FIX, hopIndex = 4),
            "the oldest and newest dot must not share a sprite",
        )
        assertNotEquals(MapPinIcon.REPEATER, mapPinIconName(PinStyle.LOCATION_FIX, hopIndex = 2))
        assertEquals(MapPinIcon.LOCATION_LATEST, mapPinIconName(PinStyle.LOCATION_FIX_LATEST))
        assertNull(mapPinHopBadge(PinStyle.LOCATION_FIX, hopIndex = 3), "a recency grade is not a hop badge")
    }

    @Test
    fun anOutOfRangeRecencyBucketClampsIntoTheRamp() {
        val last = MapPinIcon.RECENCY_BUCKET_COUNT - 1
        assertEquals(0, mapLocationFixBucket(-3))
        assertEquals(0, mapLocationFixBucket(null))
        assertEquals(last, mapLocationFixBucket(MapPinIcon.RECENCY_BUCKET_COUNT + 9))
        assertEquals("${MapPinIcon.LOCATION_FIX_PREFIX}$last", mapPinIconName(PinStyle.LOCATION_FIX, hopIndex = 99))
    }
}

class MapScaleBarTest {
    @Test
    fun equatorDegreeIsTwentyKilometersMetric() {
        val model = mapScaleBarModel(equatorDegree(), useMetric = true)
        assertNotNull(model)
        assertEquals("20 km", model.label)
        assertTrue(model.fractionOfViewport in 0.15f..0.25f)
    }

    @Test
    fun equatorDegreeUsesInjectedKilometerToken() {
        val cyrillic = LocalizedLengthSymbols(
            kilometer = "км",
            meter = "м",
            mile = "мили",
            foot = "фут",
        )
        val model = mapScaleBarModel(equatorDegree(), useMetric = true, symbols = cyrillic)
        assertNotNull(model)
        assertEquals("20 км", model.label)
    }

    @Test
    fun equatorDegreeIsTwentyMilesImperial() {
        val model = mapScaleBarModel(equatorDegree(), useMetric = false)
        assertNotNull(model)
        assertEquals("20 mi", model.label)
        assertTrue(model.fractionOfViewport in 0.25f..0.35f)
    }

    @Test
    fun shortImperialViewportUsesFeet() {
        val model = mapScaleBarModel(
            MapCameraRegion(center = LatLng(0.0, 0.0), spanLatDeg = 0.01, spanLonDeg = 0.01),
            useMetric = false,
        )
        assertNotNull(model)
        assertEquals("1000 ft", model.label)
        assertTrue(model.fractionOfViewport in 0.25f..0.30f)
    }

    @Test
    fun emptySpanHasNoBar() {
        assertNull(
            mapScaleBarModel(
                MapCameraRegion(center = LatLng(0.0, 0.0), spanLatDeg = 0.0, spanLonDeg = 0.0),
                useMetric = true,
            ),
        )
    }

    @Test
    fun usAndGbUseImperial() {
        assertFalse(localeUsesMetric("US"))
        assertFalse(localeUsesMetric("GB"))
        assertTrue(localeUsesMetric("DE"))
        assertTrue(localeUsesMetric(""))
    }

    @Test
    fun niceNumberDoesNotExceedMax() {
        assertEquals(5.0, niceNumberAtMost(7.0))
        assertEquals(20.0, niceNumberAtMost(27.0))
    }

    private fun equatorDegree() = MapCameraRegion(
        center = LatLng(0.0, 0.0),
        spanLatDeg = 1.0,
        spanLonDeg = 1.0,
    )
}
