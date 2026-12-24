package one.meshcore.map

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.testing.testContactDto
import one.meshcore.theme.AppColorSchemePreference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BestAvailableLocationTest {
    private val phone = LatLng(37.33, -122.03)
    private val node = LatLng(51.5, -0.12)

    @Test
    fun phoneFixWins() {
        assertEquals(phone, bestAvailableLocation(phoneLocation = phone, nodeLocation = node))
    }

    @Test
    fun nodePositionCoversADeniedOrMissingFix() {
        assertEquals(node, bestAvailableLocation(phoneLocation = null, nodeLocation = node))
    }

    @Test
    fun neitherMeansNothingToCenterOn() {
        assertNull(bestAvailableLocation(phoneLocation = null, nodeLocation = null))
    }
}

class LocateTapCoordinateTest {
    private val phone = LatLng(37.33, -122.03)
    private val node = LatLng(51.5, -0.12)
    private val fresh = LatLng(1.0, 2.0)

    @Test
    fun lastKnownWinsWhenAFreshFixIsNotRequired() = runTest {
        val service = FakeLocationService { fresh }

        val result = locateTapCoordinate(known = phone, locationService = service, freshFixOnly = false)

        assertEquals(phone, result)
        assertEquals(0, service.requestCount)
    }

    @Test
    fun missingKnownRequestsAFix() = runTest {
        val service = FakeLocationService { fresh }

        val result = locateTapCoordinate(known = null, locationService = service, freshFixOnly = false)

        assertEquals(fresh, result)
        assertEquals(1, service.requestCount)
    }

    @Test
    fun losIgnoresRadioFallbackAndRequestsAFreshFix() = runTest {
        val service = FakeLocationService { fresh }

        val result = locateTapCoordinate(known = node, locationService = service, freshFixOnly = true)

        assertEquals(fresh, result)
        assertEquals(1, service.requestCount)
    }

    @Test
    fun losWithoutAServiceReturnsNothing() = runTest {
        assertNull(locateTapCoordinate(known = node, locationService = null, freshFixOnly = true))
    }
}

class MapAppearanceTest {
    @Test
    fun systemFollowsResolvedChrome() {
        assertEquals(true, resolveMapIsDark(AppColorSchemePreference.SYSTEM, systemDark = true))
        assertEquals(false, resolveMapIsDark(AppColorSchemePreference.SYSTEM, systemDark = false))
    }

    @Test
    fun lightForcesLightRegardlessOfTheme() {
        assertEquals(false, resolveMapIsDark(AppColorSchemePreference.LIGHT, systemDark = true))
        assertEquals(false, resolveMapIsDark(AppColorSchemePreference.LIGHT, systemDark = false))
    }

    @Test
    fun darkForcesDarkRegardlessOfTheme() {
        assertEquals(true, resolveMapIsDark(AppColorSchemePreference.DARK, systemDark = false))
        assertEquals(true, resolveMapIsDark(AppColorSchemePreference.DARK, systemDark = true))
    }

    @Test
    fun missingStoreUsesSystemAppearance() {
        assertEquals(AppColorSchemePreference.SYSTEM, mapsAppearancePreference(null))
    }

    @Test
    fun storedMapsAppearanceIsHonored() {
        assertEquals(AppColorSchemePreference.LIGHT, mapsAppearancePreference(AppColorSchemePreference.LIGHT))
        assertEquals(AppColorSchemePreference.DARK, mapsAppearancePreference(AppColorSchemePreference.DARK))
    }

    @Test
    fun onlineDarkBasemapUsesTheDarkStyle() {
        assertEquals(
            MapTileUrls.OPEN_FREE_MAP_DARK,
            basemapStyleUrl(
                style = MapStyleSelection.STANDARD,
                preference = AppColorSchemePreference.DARK,
                systemDark = false,
                isOffline = false,
            ),
        )
    }

    @Test
    fun offlinePinsTheBasemapToLibertyEvenWhenDarkIsForced() {
        assertEquals(
            MapTileUrls.OPEN_FREE_MAP_LIBERTY,
            basemapStyleUrl(
                style = MapStyleSelection.TOPO,
                preference = AppColorSchemePreference.DARK,
                systemDark = true,
                isOffline = true,
            ),
        )
    }
}

class MapClusteringTest {
    private fun point(id: String, clusterable: Boolean) = MapPoint(
        id = id,
        coordinate = LatLng(37.33, -122.03),
        pinStyle = if (clusterable) PinStyle.CONTACT_CHAT else PinStyle.DROPPED_PIN,
        label = null,
        isClusterable = clusterable,
    )

    @Test
    fun clusterParametersMatchTheSourceOptions() {
        assertEquals(44, MapClustering.CLUSTER_RADIUS_PX)
        assertEquals(14, MapClustering.MAX_ZOOM_FOR_CLUSTERING)
        assertEquals(2.0, MapClustering.EXPANSION_ZOOM_BOOST)
    }

    @Test
    fun circleRadiusStepsMatchTheStops() {
        assertEquals(
            listOf(0 to 18f, 50 to 24f, 100 to 30f, 200 to 38f),
            MapClustering.CIRCLE_RADIUS_STEPS.map { it.pointCount to it.radiusPx },
        )
        assertEquals(MapClustering.CIRCLE_RADIUS_STOP_COUNT, MapClustering.CIRCLE_RADIUS_STEPS.size)
    }

    @Test
    fun clusterTapZoomsPastTheExpansionZoom() {
        assertEquals(9.0, MapClustering.expansionZoom(7))
    }

    @Test
    fun clusterThatCannotExpandReportsNoZoom() {
        assertNull(MapClustering.expansionZoom(-1))
    }

    @Test
    fun clusteringOffPutsEveryPinOnTheFixedSource() {
        val partition = listOf(
            point("contact-a", clusterable = true),
            point("dropped", clusterable = false),
        ).partitionByClusterable(clusteringEnabled = false)

        assertEquals(emptyList(), partition.clusterable.map { it.id })
        assertEquals(listOf("contact-a", "dropped"), partition.fixed.map { it.id })
    }

    @Test
    fun emptyInputStaysEmptyInBothBuckets() {
        val partition = emptyList<MapPoint>().partitionByClusterable(clusteringEnabled = true)
        assertEquals(emptyList(), partition.clusterable)
        assertEquals(emptyList(), partition.fixed)
    }

    @Test
    fun nodePinsClusterAndDroppedPinsDoNot() {
        val partition = listOf(
            point("contact-a", clusterable = true),
            point("dropped", clusterable = false),
            point("contact-b", clusterable = true),
        ).partitionByClusterable()

        assertEquals(listOf("contact-a", "contact-b"), partition.clusterable.map { it.id })
        assertEquals(listOf("dropped"), partition.fixed.map { it.id })
    }

    @Test
    fun contactPinsAreTheOnesThatCluster() {
        val contacts = MapNodesBuilder.pointsFromContacts(listOf(locatedContact()))
        assertEquals(contacts, contacts.partitionByClusterable().clusterable)
        assertEquals(emptyList(), contacts.partitionByClusterable().fixed)
    }

    private fun locatedContact(): ContactDto = testContactDto(
        id = Uuid.normalized("C0000000-0000-0000-0000-000000000001"),
        radioID = Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
        publicKey = ByteArray(32) { 1 },
        name = "Node",
        typeRawValue = 1,
        outPathLength = 255,
        latitude = 37.77,
        longitude = -122.42,
    )
}

class MapContentApplyTest {
    private val styleUrl = "https://tiles.example/style.json"
    private val otherStyleUrl = "https://tiles.example/dark.json"
    private val contact = MapPoint(
        id = "contact-1",
        coordinate = LatLng(37.33, -122.03),
        pinStyle = PinStyle.CONTACT_CHAT,
        label = "Base",
        isClusterable = true,
    )

    private fun content(points: List<MapPoint> = emptyList(), url: String = styleUrl) =
        MapContent(styleUrl = url, points = points, lines = emptyList())

    @Test
    fun firstPassLoadsTheStyle() {
        assertEquals(
            MapContentApplyAction.LOAD_STYLE,
            mapContentApplyAction(
                requested = content(),
                applied = AppliedMapContent(),
                hasLiveStyle = false,
                hasFramed = false,
            ),
        )
    }

    @Test
    fun pointsArrivingWhileTheStyleLoadsAreNotClaimedAsApplied() {
        assertEquals(
            MapContentApplyAction.AWAIT_STYLE,
            mapContentApplyAction(
                requested = content(points = listOf(contact)),
                applied = AppliedMapContent(styleUrl = styleUrl),
                hasLiveStyle = false,
                hasFramed = false,
            ),
        )
    }

    @Test
    fun theSamePointsApplyOnceTheStyleIsLive() {
        assertEquals(
            MapContentApplyAction.APPLY_CONTENT,
            mapContentApplyAction(
                requested = content(points = listOf(contact)),
                applied = AppliedMapContent(styleUrl = styleUrl),
                hasLiveStyle = true,
                hasFramed = false,
            ),
        )
    }

    @Test
    fun appliedContentIsLeftAlone() {
        assertEquals(
            MapContentApplyAction.SKIP,
            mapContentApplyAction(
                requested = content(points = listOf(contact)),
                applied = AppliedMapContent(styleUrl = styleUrl, points = listOf(contact), lines = emptyList()),
                hasLiveStyle = true,
                hasFramed = true,
            ),
        )
    }

    @Test
    fun renamingANodeRedrawsIt() {
        val renamed = contact.copy(label = "Ridge Repeater")
        assertEquals(
            MapContentApplyAction.APPLY_CONTENT,
            mapContentApplyAction(
                requested = content(points = listOf(renamed)),
                applied = AppliedMapContent(styleUrl = styleUrl, points = listOf(contact), lines = emptyList()),
                hasLiveStyle = true,
                hasFramed = true,
            ),
        )
    }

    @Test
    fun aNewStyleReloadsEvenWithUnchangedContent() {
        assertEquals(
            MapContentApplyAction.LOAD_STYLE,
            mapContentApplyAction(
                requested = content(points = listOf(contact), url = otherStyleUrl),
                applied = AppliedMapContent(styleUrl = styleUrl, points = listOf(contact), lines = emptyList()),
                hasLiveStyle = true,
                hasFramed = true,
            ),
        )
    }

    @Test
    fun contactsArrivingMidLoadStillReachTheStyle() {
        val host = ApplyRecorder()
        assertEquals(MapContentApplyAction.LOAD_STYLE, host.pass(content(), hasLiveStyle = false))
        assertEquals(
            MapContentApplyAction.AWAIT_STYLE,
            host.pass(content(points = listOf(contact)), hasLiveStyle = false),
        )
        assertEquals(
            MapContentApplyAction.APPLY_CONTENT,
            host.pass(content(points = listOf(contact)), hasLiveStyle = true),
        )
        assertEquals(listOf(contact), host.applied.points)
        assertEquals(
            MapContentApplyAction.SKIP,
            host.pass(content(points = listOf(contact)), hasLiveStyle = true),
        )
    }

    @Test
    fun anEmptyFirstPassDoesNotCountAsFramed() {
        assertEquals(false, canFrameInitialCamera(initialCamera = null, points = emptyList()))

        val host = ApplyRecorder()
        assertEquals(MapContentApplyAction.LOAD_STYLE, host.pass(content(), hasLiveStyle = false))
        assertEquals(MapContentApplyAction.APPLY_CONTENT, host.pass(content(), hasLiveStyle = true))
        assertEquals(
            MapContentApplyAction.APPLY_CONTENT,
            host.pass(content(points = listOf(contact)), hasLiveStyle = true),
            "the pins arriving must still reach a framing pass",
        )
    }

    @Test
    fun aSavedCameraFramesWithoutPinsUnlessItIsUnusable() {
        val saved = MapCameraRegion(center = LatLng(37.33, -122.03), spanLatDeg = 0.2, spanLonDeg = 0.2)
        assertEquals(true, canFrameInitialCamera(saved, points = emptyList()))
        assertEquals(true, canFrameInitialCamera(initialCamera = null, points = listOf(contact)))
        assertEquals(
            false,
            canFrameInitialCamera(saved.copy(spanLatDeg = Double.NaN), points = emptyList()),
            "a region the camera would refuse cannot count as framing",
        )
    }
}

private class ApplyRecorder(private val initialCamera: MapCameraRegion? = null) {
    var applied = AppliedMapContent()
        private set
    private var hasFramed = false

    fun pass(requested: MapContent, hasLiveStyle: Boolean): MapContentApplyAction {
        val action = mapContentApplyAction(requested, applied, hasLiveStyle, hasFramed)
        when (action) {
            MapContentApplyAction.LOAD_STYLE -> applied = applied.copy(styleUrl = requested.styleUrl)
            MapContentApplyAction.APPLY_CONTENT -> {
                applied = AppliedMapContent(requested.styleUrl, requested.points, requested.lines)
                if (canFrameInitialCamera(initialCamera, requested.points)) hasFramed = true
            }
            MapContentApplyAction.SKIP, MapContentApplyAction.AWAIT_STYLE -> Unit
        }
        return action
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MapDisplayPreferencesStoreTest {
    @Test
    fun defaultsWhenNothingPersisted() = runTest {
        val store = MapDisplayPreferencesStore(InMemoryPreferencesStore(), backgroundScope)
        runCurrent()

        assertEquals(false, store.showDiscoveredNodesOnMap.value)
        assertEquals(AppColorSchemePreference.SYSTEM, store.mapColorScheme.value)
        assertEquals(MapStyleSelection.STANDARD, store.mapStyle.value)
        assertEquals(true, store.mapShowLabels.value)
        assertEquals(true, store.mapClusteringEnabled.value)
        assertEquals(false, store.mapNorthLocked.value)
    }

    @Test
    fun setterPersistsAndReloads() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = MapDisplayPreferencesStore(prefs, backgroundScope)

        store.setShowDiscoveredNodesOnMap(true)
        store.setMapColorScheme(AppColorSchemePreference.DARK)
        store.setMapStyle(MapStyleSelection.TOPO)
        store.setMapShowLabels(false)
        store.setMapClusteringEnabled(false)
        store.setMapNorthLocked(true)
        runCurrent()

        assertEquals(true, prefs.getBoolean(PersistenceKeys.SHOW_DISCOVERED_NODES_ON_MAP))
        assertEquals("dark", prefs.getString(PersistenceKeys.MAP_COLOR_SCHEME_PREFERENCE))
        assertEquals("topo", prefs.getString(PersistenceKeys.MAP_STYLE_SELECTION))
        assertEquals(false, prefs.getBoolean(PersistenceKeys.MAP_SHOW_LABELS))
        assertEquals(false, prefs.getBoolean(PersistenceKeys.MAP_CLUSTERING_ENABLED))
        assertEquals(true, prefs.getBoolean(PersistenceKeys.MAP_NORTH_LOCKED))

        val reloaded = MapDisplayPreferencesStore(prefs, backgroundScope)
        runCurrent()

        assertEquals(true, reloaded.showDiscoveredNodesOnMap.value)
        assertEquals(AppColorSchemePreference.DARK, reloaded.mapColorScheme.value)
        assertEquals(MapStyleSelection.TOPO, reloaded.mapStyle.value)
        assertEquals(false, reloaded.mapShowLabels.value)
        assertEquals(false, reloaded.mapClusteringEnabled.value)
        assertEquals(true, reloaded.mapNorthLocked.value)
    }

    @Test
    fun loadReadsExistingRawValues() = runTest {
        val prefs = InMemoryPreferencesStore(
            mapOf(
                PersistenceKeys.SHOW_DISCOVERED_NODES_ON_MAP to true,
                PersistenceKeys.MAP_COLOR_SCHEME_PREFERENCE to "light",
                PersistenceKeys.MAP_STYLE_SELECTION to "satellite",
            ),
        )
        val store = MapDisplayPreferencesStore(prefs, backgroundScope)
        runCurrent()

        assertEquals(true, store.showDiscoveredNodesOnMap.value)
        assertEquals(AppColorSchemePreference.LIGHT, store.mapColorScheme.value)
        assertEquals(MapStyleSelection.SATELLITE, store.mapStyle.value)
    }

    @Test
    fun mapStyleFromRawFallsBackToStandard() {
        assertEquals(MapStyleSelection.STANDARD, mapStyleFromRaw(null))
        assertEquals(MapStyleSelection.STANDARD, mapStyleFromRaw("nope"))
        assertEquals(MapStyleSelection.TOPO, mapStyleFromRaw("topo"))
    }
}

class MapFeaturePropertiesTest {
    private val here = LatLng(47.6, -122.3)
    private val there = LatLng(47.7, -122.2)

    @Test
    fun aHopPointCarriesItsOrdinalAndItsNumberedSprite() {
        val point = MapPoint(
            id = "path-hop-2",
            coordinate = here,
            pinStyle = PinStyle.REPEATER_HOP,
            label = "Ridge",
            isClusterable = false,
            hopIndex = 2,
        )
        val properties = point.featureProperties()
        assertEquals(2, properties.hopIndex, "the hop ordinal must reach the renderer")
        assertEquals("${MapPinIcon.REPEATER_HOP_PREFIX}2", properties.icon)
        assertEquals("Ridge", properties.label)
        assertNull(properties.badgeText)
    }

    @Test
    fun anSnrBadgePointCarriesItsPillTextAndNoOrdinal() {
        val badge = snrBadge(
            id = "trace-badge-1",
            from = here,
            to = there,
            snr = 5.5,
            formatter = MetricSnrBadgeFormatter(),
        )
        val properties = badge.featureProperties()
        assertEquals(badge.badgeText, properties.badgeText, "the pill label must reach the renderer")
        assertEquals(MapPinIcon.BADGE, properties.icon)
        assertNull(properties.hopIndex)
    }

    @Test
    fun aPlainContactCarriesNeitherOrdinalNorBadge() {
        val point = MapPoint(
            id = "contact-1",
            coordinate = here,
            pinStyle = PinStyle.CONTACT_CHAT,
            label = "Base",
            isClusterable = true,
        )
        val properties = point.featureProperties()
        assertNull(properties.hopIndex)
        assertNull(properties.badgeText)
        assertEquals(PinStyle.CONTACT_CHAT.rawValue, properties.pinStyle)
    }

    @Test
    fun aTeardropAnchorsOnItsTipAndAFlatMarkerOnItsCentre() {
        fun anchorOf(style: PinStyle) = MapPoint(
            id = "p",
            coordinate = here,
            pinStyle = style,
            label = null,
            isClusterable = false,
        ).featureProperties().anchor

        assertEquals(MapPinAnchor.BOTTOM.rawValue, anchorOf(PinStyle.CONTACT_CHAT))
        assertEquals(MapPinAnchor.BOTTOM.rawValue, anchorOf(PinStyle.DROPPED_PIN))
        assertEquals(MapPinAnchor.BOTTOM.rawValue, anchorOf(PinStyle.LOCATION_FIX_LATEST))
        assertEquals(MapPinAnchor.CENTER.rawValue, anchorOf(PinStyle.CROSSHAIR))
        assertEquals(MapPinAnchor.CENTER.rawValue, anchorOf(PinStyle.OBSTRUCTION))
        assertEquals(MapPinAnchor.CENTER.rawValue, anchorOf(PinStyle.LOCATION_FIX))
    }

    @Test
    fun everyLineCarriesItsOwnOpacity() {
        val dim = MapLine(id = "los-ar", coordinates = listOf(here, there), style = LineStyle.LOS, opacity = 0.25)
        val active = MapLine(id = "los-rb", coordinates = listOf(here, there), style = LineStyle.LOS, opacity = 0.9)
        assertEquals(0.25, dim.featureProperties().opacity, "the dimmed segment must reach the renderer dimmed")
        assertEquals(0.9, active.featureProperties().opacity)
        assertEquals(LineStyle.LOS.rawValue, dim.featureProperties().lineStyle)
    }

    @Test
    fun anUnusableOpacityNormalizesBeforeItReachesTheNativeRenderer() {
        val nan = MapLine(id = "l", coordinates = listOf(here, there), style = LineStyle.LOS, opacity = Double.NaN)
        val over = MapLine(id = "l", coordinates = listOf(here, there), style = LineStyle.LOS, opacity = 4.0)
        val under = MapLine(id = "l", coordinates = listOf(here, there), style = LineStyle.LOS, opacity = -1.0)
        assertEquals(1.0, nan.featureProperties().opacity)
        assertEquals(1.0, over.featureProperties().opacity)
        assertEquals(0.0, under.featureProperties().opacity)
    }

    @Test
    fun liveMapDotPinsCenterAnchorMapIconsAndHitTargets() {
        val repeater = MapPoint(
            id = "rep-1",
            coordinate = here,
            pinStyle = PinStyle.REPEATER_DOT,
            label = null,
            isClusterable = false,
        ).featureProperties()
        val selected = MapPoint(
            id = "rep-2",
            coordinate = here,
            pinStyle = PinStyle.REPEATER_DOT_SELECTED,
            label = null,
            isClusterable = false,
        ).featureProperties()
        val radio = MapPoint(
            id = "radio",
            coordinate = here,
            pinStyle = PinStyle.RADIO_DOT,
            label = null,
            isClusterable = false,
        ).featureProperties()

        assertEquals(MapPinAnchor.CENTER.rawValue, repeater.anchor)
        assertEquals(MapPinAnchor.CENTER.rawValue, selected.anchor)
        assertEquals(MapPinAnchor.CENTER.rawValue, radio.anchor)
        assertEquals(MapPinIcon.REPEATER_DOT, repeater.icon)
        assertEquals(MapPinIcon.REPEATER_DOT_SELECTED, selected.icon)
        assertEquals(MapPinIcon.RADIO_DOT, radio.icon)
        assertTrue(PinStyle.REPEATER_DOT.usesExpandedHitTarget)
        assertTrue(PinStyle.REPEATER_DOT_SELECTED.usesExpandedHitTarget)
        assertFalse(PinStyle.RADIO_DOT.usesExpandedHitTarget)
    }

    @Test
    fun liveTrailLineCarriesColorHexIntoPropertiesAndEquality() {
        val solid = MapLine(
            id = "pkt#0#0",
            coordinates = listOf(here, there),
            style = LineStyle.LIVE_TRAIL_SOLID,
            opacity = 0.75,
            colorHex = "#E03672",
        )
        val sameSolid = MapLine(
            id = "pkt#0#0",
            coordinates = listOf(here, there),
            style = LineStyle.LIVE_TRAIL_SOLID,
            opacity = 0.75,
            colorHex = "#E03672",
        )
        val otherColor = MapLine(
            id = "pkt#0#0",
            coordinates = listOf(here, there),
            style = LineStyle.LIVE_TRAIL_SOLID,
            opacity = 0.75,
            colorHex = "#2985FF",
        )

        assertEquals("#E03672", solid.featureProperties().colorHex)
        assertEquals(LineStyle.LIVE_TRAIL_SOLID.rawValue, solid.featureProperties().lineStyle)
        assertEquals(solid, sameSolid)
        assertEquals(solid.hashCode(), sameSolid.hashCode())
        assertNotEquals(solid, otherColor)
    }
}
