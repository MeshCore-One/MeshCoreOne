package one.meshcore.map.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactServiceEvent
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.VContactIdentity
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapCameraStore
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapLoadError
import one.meshcore.map.MapPoint
import one.meshcore.map.MapStyleDisabledReason
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.PinStyle
import one.meshcore.map.canFrameInitialCamera
import one.meshcore.map.hasPinsForCenterAll
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.navigation.MapFocusRequest
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.clearDroppedMapPin
import one.meshcore.navigation.clearPendingMapFocus
import one.meshcore.navigation.setDroppedMapPin
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.testing.testContactDto
import java.lang.reflect.Proxy
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapScreenDecisionsTest {
    private fun contactStore(contacts: List<ContactDto>): ContactStore = FetchContactsStore { contacts }

    @Test
    fun focusDropsOnePinAndCentersTheCamera() {
        val state = MapScreenState()
        state.prefsLoaded = true
        val versionBefore = state.cameraTarget.version
        var dropped: MapFocusRequest? = null
        var cleared = false
        state.applyPendingMapFocus(
            MapFocusRequest(latitude = 10.0, longitude = 20.0),
            onSetDroppedMapPin = { latitude, longitude ->
                dropped = MapFocusRequest(latitude, longitude)
            },
            onClearMapFocus = { cleared = true },
        )
        val pin = focusedMapPin(dropped)
        val loaded = mapLoadPins(
            contacts = emptyList(),
            discoveredSnapshot = emptyList(),
            activeRadio = null,
            mapFilter = MapFilterState(),
            now = 1_000L,
            droppedPin = pin,
        )
        val droppedPins = loaded.points.filter { it.pinStyle == PinStyle.DROPPED_PIN }
        assertEquals(1, droppedPins.size)
        assertEquals(FOCUSED_PIN_ID, droppedPins.single().id)
        assertEquals(LatLng(10.0, 20.0), droppedPins.single().coordinate)
        assertEquals(LatLng(10.0, 20.0), state.cameraTarget.region?.center)
        assertEquals(FOCUS_SPAN_DEG, state.cameraTarget.region?.spanLatDeg)
        assertEquals(FOCUS_SPAN_DEG, state.cameraTarget.region?.spanLonDeg)
        assertTrue(state.cameraTarget.version > versionBefore)
        assertTrue(cleared)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun clearFocusedPinRemovesTheDroppedPin() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val state = MapScreenState()
        state.prefsLoaded = true
        state.applyPendingMapFocus(
            MapFocusRequest(latitude = 10.0, longitude = 20.0),
            onSetDroppedMapPin = nav::setDroppedMapPin,
            onClearMapFocus = nav::clearPendingMapFocus,
        )
        val focused = focusedMapPin(nav.droppedMapPin.value)
        assertEquals(PinStyle.DROPPED_PIN, focused?.pinStyle)
        nav.clearDroppedMapPin()
        val cleared = focusedMapPin(nav.droppedMapPin.value)
        assertNull(cleared)
        val loaded = mapLoadPins(
            contacts = emptyList(),
            discoveredSnapshot = emptyList(),
            activeRadio = null,
            mapFilter = MapFilterState(),
            now = 1_000L,
            droppedPin = cleared,
        )
        assertFalse(loaded.points.any { it.pinStyle == PinStyle.DROPPED_PIN })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun focusOverwritesTheDroppedPin() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val state = MapScreenState()
        state.prefsLoaded = true
        state.applyPendingMapFocus(
            MapFocusRequest(latitude = 10.0, longitude = 20.0),
            onSetDroppedMapPin = nav::setDroppedMapPin,
            onClearMapFocus = nav::clearPendingMapFocus,
        )
        state.applyPendingMapFocus(
            MapFocusRequest(latitude = 30.0, longitude = 40.0),
            onSetDroppedMapPin = nav::setDroppedMapPin,
            onClearMapFocus = nav::clearPendingMapFocus,
        )
        val pin = focusedMapPin(nav.droppedMapPin.value)
        val loaded = mapLoadPins(
            contacts = emptyList(),
            discoveredSnapshot = emptyList(),
            activeRadio = null,
            mapFilter = MapFilterState(),
            now = 1_000L,
            droppedPin = pin,
        )
        val droppedPins = loaded.points.filter { it.pinStyle == PinStyle.DROPPED_PIN }
        assertEquals(1, droppedPins.size)
        assertEquals(30.0, pin?.coordinate?.latitude)
        assertEquals(30.0, droppedPins.single().coordinate.latitude)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun loadKeepsTheDroppedPinAndTheContact() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val state = MapScreenState()
        state.prefsLoaded = true
        val located = contact(name = "Located", keyByte = 1)
        val service = contactStore(listOf(located))
        state.applyPendingMapFocus(
            MapFocusRequest(latitude = 10.0, longitude = 20.0),
            onSetDroppedMapPin = nav::setDroppedMapPin,
            onClearMapFocus = nav::clearPendingMapFocus,
        )
        state.reloadMapContacts(service, RADIO) { error -> error.message.orEmpty() }
        val pin = focusedMapPin(nav.droppedMapPin.value)
        val loaded = mapLoadPins(
            contacts = state.contactsById.values,
            discoveredSnapshot = emptyList(),
            activeRadio = RADIO,
            mapFilter = state.mapFilter,
            now = 1_000L,
            droppedPin = pin,
        )
        val dropped = loaded.points.first { it.pinStyle == PinStyle.DROPPED_PIN }
        assertEquals(FOCUSED_PIN_ID, dropped.id)
        assertEquals(LatLng(10.0, 20.0), dropped.coordinate)
        assertTrue(loaded.points.any { it.id == located.id.value })
        assertNull(state.loadError)
    }

    @Test
    fun savedCameraRestoresOnAFreshMap() {
        val state = MapScreenState()
        assertNull(state.initialCamera)
        assertNull(state.viewportRegion)
        assertNull(state.cameraTarget.region)
        val stored = MapCameraStore.encode(
            MapCameraRegion(
                center = LatLng(SAVED_CAMERA_LATITUDE, SAVED_CAMERA_LONGITUDE),
                spanLatDeg = SAVED_CAMERA_SPAN_DEG,
                spanLonDeg = SAVED_CAMERA_SPAN_DEG,
            ),
        )
        val versionBefore = state.cameraTarget.version
        state.restoreSavedCamera(stored, hasPendingFocus = false, hasDroppedPin = false)
        val restored = assertNotNull(state.initialCamera)
        assertEquals(SAVED_CAMERA_LATITUDE, restored.center.latitude)
        assertEquals(SAVED_CAMERA_LONGITUDE, restored.center.longitude)
        assertEquals(SAVED_CAMERA_SPAN_DEG, restored.spanLatDeg)
        assertEquals(SAVED_CAMERA_SPAN_DEG, restored.spanLonDeg)
        assertEquals(restored, state.viewportRegion)
        assertTrue(canFrameInitialCamera(restored, emptyList()))
        assertEquals(versionBefore, state.cameraTarget.version)
        assertNull(state.cameraTarget.region)
    }

    @Test
    fun nothingSavedFramesTheLoadedContact() = runTest {
        val state = MapScreenState()
        state.prefsLoaded = true
        state.restoreSavedCamera(null, hasPendingFocus = false, hasDroppedPin = false)
        assertNull(state.initialCamera)
        assertNull(state.viewportRegion)
        assertNull(state.cameraTarget.region)
        val located = contact(name = "Located", keyByte = 1)
        val service = contactStore(listOf(located))
        state.reloadMapContacts(service, RADIO) { error -> error.message.orEmpty() }
        val loaded = mapLoadPins(
            contacts = state.contactsById.values,
            discoveredSnapshot = emptyList(),
            activeRadio = RADIO,
            mapFilter = state.mapFilter,
            now = 1_000L,
            droppedPin = null,
        )
        val contactPin = loaded.contactPoints.single()
        val versionBefore = state.cameraTarget.version
        state.frameContactsWhenNothingSaved(loaded.contactPoints, loaded.discoveredPoints)
        val framed = assertNotNull(state.viewportRegion)
        assertEquals(contactPin.coordinate, framed.center)
        assertEquals(framed, state.cameraTarget.region)
        assertTrue(state.cameraTarget.version > versionBefore)
        assertNull(state.initialCamera)
        assertNull(state.loadError)
    }

    @Test
    fun nothingSavedLeavesTheCameraUnsetWhenThereAreNoContacts() = runTest {
        val state = MapScreenState()
        state.prefsLoaded = true
        state.restoreSavedCamera(null, hasPendingFocus = false, hasDroppedPin = false)
        assertNull(state.initialCamera)
        assertNull(state.viewportRegion)
        assertNull(state.cameraTarget.region)
        val service = contactStore(emptyList())
        state.reloadMapContacts(service, RADIO) { error -> error.message.orEmpty() }
        val loaded = mapLoadPins(
            contacts = state.contactsById.values,
            discoveredSnapshot = emptyList(),
            activeRadio = RADIO,
            mapFilter = state.mapFilter,
            now = 1_000L,
            droppedPin = null,
        )
        assertTrue(loaded.contactPoints.isEmpty())
        assertTrue(loaded.discoveredPoints.isEmpty())
        val versionBefore = state.cameraTarget.version
        state.frameContactsWhenNothingSaved(loaded.contactPoints, loaded.discoveredPoints)
        assertNull(state.viewportRegion)
        assertNull(state.cameraTarget.region)
        assertEquals(versionBefore, state.cameraTarget.version)
        assertNull(state.initialCamera)
        assertNull(state.loadError)
    }

    @Test
    fun pendingFocusLeavesTheSavedCameraUnset() {
        val state = MapScreenState()
        assertNull(state.initialCamera)
        assertNull(state.viewportRegion)
        assertNull(state.cameraTarget.region)
        val stored = MapCameraStore.encode(
            MapCameraRegion(
                center = LatLng(SAVED_CAMERA_LATITUDE, SAVED_CAMERA_LONGITUDE),
                spanLatDeg = SAVED_CAMERA_SPAN_DEG,
                spanLonDeg = SAVED_CAMERA_SPAN_DEG,
            ),
        )
        val versionBefore = state.cameraTarget.version
        state.restoreSavedCamera(stored, hasPendingFocus = true, hasDroppedPin = false)
        assertNull(state.initialCamera)
        assertNull(state.viewportRegion)
        assertNull(state.cameraTarget.region)
        assertEquals(versionBefore, state.cameraTarget.version)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun droppedPinKeepsTheCameraWhenARegionIsSaved() = runTest(UnconfinedTestDispatcher()) {
        val nav = NavigationCoordinator(backgroundScope)
        val state = MapScreenState()
        state.prefsLoaded = true
        state.applyPendingMapFocus(
            MapFocusRequest(latitude = 10.0, longitude = 20.0),
            onSetDroppedMapPin = nav::setDroppedMapPin,
            onClearMapFocus = nav::clearPendingMapFocus,
        )
        val pin = assertNotNull(focusedMapPin(nav.droppedMapPin.value))
        val aimed = assertNotNull(state.cameraTarget.region)
        assertEquals(pin.coordinate, aimed.center)
        val stored = MapCameraStore.encode(
            MapCameraRegion(
                center = LatLng(SAVED_CAMERA_LATITUDE, SAVED_CAMERA_LONGITUDE),
                spanLatDeg = SAVED_CAMERA_SPAN_DEG,
                spanLonDeg = SAVED_CAMERA_SPAN_DEG,
            ),
        )
        state.restoreSavedCamera(
            stored,
            hasPendingFocus = false,
            hasDroppedPin = nav.droppedMapPin.value != null,
        )
        assertEquals(pin.coordinate, state.cameraTarget.region?.center)
        assertEquals(aimed, state.cameraTarget.region)
        assertNull(state.initialCamera)
        assertNull(state.viewportRegion)
    }

    @Test
    fun aimedCameraStaysWhenARegionIsSaved() {
        val state = MapScreenState()
        val aimed = MapCameraRegion(
            center = LatLng(1.0, 2.0),
            spanLatDeg = SAVED_CAMERA_SPAN_DEG,
            spanLonDeg = SAVED_CAMERA_SPAN_DEG,
        )
        state.cameraTarget = state.cameraTarget.requesting(aimed)
        assertEquals(aimed, state.cameraTarget.region)
        assertNull(state.initialCamera)
        assertNull(state.viewportRegion)
        val stored = MapCameraStore.encode(
            MapCameraRegion(
                center = LatLng(SAVED_CAMERA_LATITUDE, SAVED_CAMERA_LONGITUDE),
                spanLatDeg = SAVED_CAMERA_SPAN_DEG,
                spanLonDeg = SAVED_CAMERA_SPAN_DEG,
            ),
        )
        state.restoreSavedCamera(stored, hasPendingFocus = false, hasDroppedPin = false)
        assertEquals(aimed, state.cameraTarget.region)
        assertNull(state.initialCamera)
        assertNull(state.viewportRegion)
    }

    @Test
    fun discoveredRowsKeepLocatedNodesThatAreNotAlreadyContacts() {
        val ada = contact(name = "Ada", keyByte = 1)
        val shown = discoveredRowsForRadio(
            snapshot = listOf(
                discovered(name = "Ada", keyByte = 1, radio = RADIO, latitude = 1.0, longitude = 2.0),
                discovered(name = "Ridge", keyByte = 2, radio = RADIO, latitude = 3.0, longitude = 4.0),
                discovered(name = "Other", keyByte = 3, radio = OTHER_RADIO, latitude = 5.0, longitude = 6.0),
                discovered(name = "Unlocated", keyByte = 4, radio = RADIO, latitude = 0.0, longitude = 0.0),
            ),
            activeRadio = RADIO,
            contacts = listOf(ada),
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
        )
        assertEquals(listOf("Ridge"), shown.map { it.name })
    }

    @Test
    fun loadWithDiscoveredOffShowsOnlyTheContact() {
        val located = contact(name = "Located", keyByte = 1)
        val node = discovered(name = "Discovered", keyByte = 2, radio = RADIO, latitude = 38.0, longitude = -122.0)
        val loaded = mapLoadPins(
            contacts = listOf(located),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = false),
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(listOf(located.id.value), loaded.points.map { it.id })
        assertEquals(LatLng(located.latitude, located.longitude), loaded.points.single().coordinate)
        assertEquals(emptyList(), loaded.discovered)
    }

    @Test
    fun loadWithDiscoveredOnUnionsTheLocatedContactAndNode() {
        val located = contact(name = "Located", keyByte = 1)
        val node = discovered(name = "Discovered", keyByte = 2, radio = RADIO, latitude = 38.0, longitude = -122.0)
        val loaded = mapLoadPins(
            contacts = listOf(located),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(setOf(located.id.value, node.id.value), loaded.points.map { it.id }.toSet())
    }

    @Test
    fun loadWithDiscoveredOnKeepsTheContactWhenKeysMatch() {
        val located = contact(name = "Located", keyByte = 1)
        val node = discovered(name = "Discovered", keyByte = 1, radio = RADIO, latitude = 38.0, longitude = -122.0)
        val loaded = mapLoadPins(
            contacts = listOf(located),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(listOf(located.id.value), loaded.points.map { it.id })
        assertEquals(LatLng(located.latitude, located.longitude), loaded.points.single().coordinate)
        assertEquals(emptyList(), loaded.discovered)
    }

    @Test
    fun loadWithDiscoveredOnDropsAnUnlocatedSharedKey() {
        val unlocated = contact(name = "Unlocated", keyByte = 1).copy(latitude = 0.0, longitude = 0.0)
        val node = discovered(name = "Discovered", keyByte = 1, radio = RADIO, latitude = 38.0, longitude = -122.0)
        val loaded = mapLoadPins(
            contacts = listOf(unlocated),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(emptyList(), loaded.visibleContacts)
        assertEquals(emptyList(), loaded.discovered)
        assertEquals(emptyList(), loaded.points)
    }

    @Test
    fun centerOnAllIncludesTheFarNodeOnlyWhenDiscoveredIsOn() = runTest {
        val contactLatitude = 37.0
        val contactLongitude = -122.0
        val farDiscoveredLatitude = 45.0
        val farDiscoveredLongitude = -100.0
        val located = contact(name = "Located", keyByte = 1).copy(
            latitude = contactLatitude,
            longitude = contactLongitude,
        )
        val node = discovered(
            name = "Discovered",
            keyByte = 2,
            radio = RADIO,
            latitude = farDiscoveredLatitude,
            longitude = farDiscoveredLongitude,
        )
        val state = MapScreenState()
        val preferences = InMemoryPreferencesStore()
        val withDiscovered = mapLoadPins(
            contacts = listOf(located),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        state.centerAll(
            withDiscovered.contactPoints,
            withDiscovered.discoveredPoints,
            this,
            preferences,
        )
        val union = assertNotNull(state.viewportRegion)
        val unionMinLat = union.center.latitude - union.spanLatDeg / 2
        val unionMaxLat = union.center.latitude + union.spanLatDeg / 2
        assertTrue(unionMinLat <= contactLatitude)
        assertTrue(unionMaxLat >= farDiscoveredLatitude)

        val contactsOnlyLoad = mapLoadPins(
            contacts = listOf(located),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = false),
            now = 1_000L,
            droppedPin = null,
        )
        state.centerAll(
            contactsOnlyLoad.contactPoints,
            contactsOnlyLoad.discoveredPoints,
            this,
            preferences,
        )
        val contactsOnly = assertNotNull(state.viewportRegion)
        val contactsMaxLat = contactsOnly.center.latitude + contactsOnly.spanLatDeg / 2
        assertTrue(contactsMaxLat < farDiscoveredLatitude)
    }

    @Test
    fun centerOnAllStaysEnabledWhenOnlyADiscoveredNodeIsLocated() = runTest {
        val discoveredLatitude = 38.0
        val discoveredLongitude = -122.0
        val node = discovered(
            name = "Discovered",
            keyByte = 2,
            radio = RADIO,
            latitude = discoveredLatitude,
            longitude = discoveredLongitude,
        )
        val loaded = mapLoadPins(
            contacts = emptyList(),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        assertTrue(hasPinsForCenterAll(loaded.contactPoints, loaded.discoveredPoints))
        assertEquals(emptyList(), loaded.visibleContacts)
        val state = MapScreenState()
        state.centerAll(
            loaded.contactPoints,
            loaded.discoveredPoints,
            this,
            InMemoryPreferencesStore(),
        )
        val region = assertNotNull(state.viewportRegion)
        assertEquals(discoveredLatitude, region.center.latitude)
        assertEquals(discoveredLongitude, region.center.longitude)
    }

    @Test
    fun centerOnAllStaysDisabledWhenDiscoveredIsOff() = runTest {
        val discoveredLatitude = 38.0
        val discoveredLongitude = -122.0
        val node = discovered(
            name = "Discovered",
            keyByte = 2,
            radio = RADIO,
            latitude = discoveredLatitude,
            longitude = discoveredLongitude,
        )
        val loaded = mapLoadPins(
            contacts = emptyList(),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = false),
            now = 1_000L,
            droppedPin = null,
        )
        assertFalse(hasPinsForCenterAll(loaded.contactPoints, loaded.discoveredPoints))
        val state = MapScreenState()
        state.centerAll(
            loaded.contactPoints,
            loaded.discoveredPoints,
            this,
            InMemoryPreferencesStore(),
        )
        assertNull(state.viewportRegion)
    }

    @Test
    fun nilProvidersClearPinsAndError() {
        val contactLatitude = 37.0
        val contactLongitude = -122.0
        val discoveredLatitude = 38.0
        val discoveredLongitude = -122.0
        val located = contact(name = "Located", keyByte = 1).copy(
            latitude = contactLatitude,
            longitude = contactLongitude,
        )
        val node = discovered(
            name = "Discovered",
            keyByte = 2,
            radio = RADIO,
            latitude = discoveredLatitude,
            longitude = discoveredLongitude,
        )
        val shown = mapLoadPins(
            contacts = listOf(located),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        assertTrue(shown.points.isNotEmpty())
        val state = MapScreenState()
        state.contactsById = mapOf(located.id.value to located)
        state.loadError = MapLoadError.ServiceMessage("stale")
        state.hasCompletedInitialContactLoad = true
        state.contactsLoadChrome = true
        state.clearContactsWhenSourceMissing()
        assertEquals(emptyMap(), state.contactsById)
        assertNull(state.loadError)
        assertFalse(state.contactsLoadChrome)
        assertFalse(state.hasCompletedInitialContactLoad)
        val cleared = mapLoadPins(
            contacts = state.contactsById.values,
            discoveredSnapshot = listOf(node),
            activeRadio = null,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(emptyList(), cleared.discovered)
        assertEquals(emptyList(), cleared.visibleContacts)
        assertEquals(emptyList(), cleared.points)
        state.mapFilter = MapFilterState(showDiscovered = true)
        val warmed = mapLoadPins(
            contacts = state.contactsById.values,
            discoveredSnapshot = listOf(node),
            activeRadio = null,
            mapFilter = state.mapFilter,
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(emptyList(), warmed.points)
        assertFalse(state.hasCompletedInitialContactLoad)
    }

    @Test
    fun unlocatedDiscoveredNodeStaysOffTheMap() {
        val node = discovered(
            name = "Discovered",
            keyByte = 2,
            radio = RADIO,
            latitude = 0.0,
            longitude = 0.0,
        )
        val loaded = mapLoadPins(
            contacts = emptyList(),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(emptyList(), loaded.discovered)
        assertEquals(emptyList(), loaded.points)
        assertFalse(hasPinsForCenterAll(loaded.contactPoints, loaded.discoveredPoints))
    }

    @Test
    fun invalidDiscoveredLatitudeStaysOffTheMap() {
        val invalidLatitude = 999.0
        val discoveredLongitude = -122.0
        val node = discovered(
            name = "Discovered",
            keyByte = 2,
            radio = RADIO,
            latitude = invalidLatitude,
            longitude = discoveredLongitude,
        )
        val loaded = mapLoadPins(
            contacts = emptyList(),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(emptyList(), loaded.discovered)
        assertEquals(emptyList(), loaded.points)
    }

    @Test
    fun newerDiscoveredOffLoadKeepsTheContact() = runTest {
        val contactLatitude = 37.0
        val contactLongitude = -122.0
        val discoveredLatitude = 38.0
        val discoveredLongitude = -122.0
        val located = contact(name = "Located", keyByte = 1).copy(
            latitude = contactLatitude,
            longitude = contactLongitude,
        )
        val node = discovered(
            name = "Discovered",
            keyByte = 2,
            radio = RADIO,
            latitude = discoveredLatitude,
            longitude = discoveredLongitude,
        )
        val entered = CompletableDeferred<Unit>()
        val releaseOlder = CompletableDeferred<Unit>()
        val service = OverlappingContactFetch(entered, releaseOlder, listOf(located))
        val state = MapScreenState()
        val preferences = InMemoryPreferencesStore()
        state.updateMapFilter(MapFilterState(showDiscovered = true), preferences, this)
        val older = async {
            state.reloadMapContacts(service, RADIO) { error -> error.message.orEmpty() }
        }
        entered.await()
        assertTrue(state.contactsLoadChrome)
        val shown = mapLoadPins(
            contacts = listOf(located),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = state.mapFilter,
            now = 1_000L,
            droppedPin = null,
        )
        assertTrue(shown.points.any { it.id == node.id.value })
        state.updateMapFilter(MapFilterState(showDiscovered = false), preferences, this)
        state.reloadMapContacts(service, RADIO) { error -> error.message.orEmpty() }
        releaseOlder.complete(Unit)
        older.await()
        val hidden = mapLoadPins(
            contacts = state.contactsById.values,
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = state.mapFilter,
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(emptyList(), hidden.discovered)
        assertEquals(1, hidden.visibleContacts.size)
        assertEquals(located.id, hidden.visibleContacts.first().id)
        assertEquals(listOf(located.id.value), hidden.points.map { it.id })
        assertFalse(state.contactsLoadChrome)
    }

    @Test
    fun pointLookupResolvesTheContactAndTheNode() {
        val contactLatitude = 37.0
        val contactLongitude = -122.0
        val discoveredLatitude = 38.0
        val discoveredLongitude = -122.0
        val located = contact(name = "Located", keyByte = 1).copy(
            latitude = contactLatitude,
            longitude = contactLongitude,
        )
        val node = discovered(
            name = "Discovered",
            keyByte = 2,
            radio = RADIO,
            latitude = discoveredLatitude,
            longitude = discoveredLongitude,
        )
        val loaded = mapLoadPins(
            contacts = listOf(located),
            discoveredSnapshot = listOf(node),
            activeRadio = RADIO,
            mapFilter = MapFilterState(showDiscovered = true),
            now = 1_000L,
            droppedPin = null,
        )
        val contactsByPoint = visibleContactsByPointId(loaded.visibleContacts, loaded.contactPoints)
        val nodesByPoint = loaded.discovered.associateBy { it.id.value }
        val unknown = Uuid.normalized("E0000000-0000-0000-0000-000000000099")
        assertEquals(located.id, contactsByPoint[located.id.value]?.id)
        assertEquals(node.id, nodesByPoint[node.id.value]?.id)
        assertNull(contactsByPoint[node.id.value])
        assertNull(nodesByPoint[located.id.value])
        assertNull(contactsByPoint[unknown.value])
        assertNull(nodesByPoint[unknown.value])
    }

    @Test
    fun filterPermutationsControlVisiblePinsAndDiscoveredRows() = runTest {
        val chat = contact(name = "Chat", keyByte = 1).copy(latitude = 37.0, longitude = -122.0)
        val repeater = contact(name = "Repeater", keyByte = 2).copy(
            latitude = 37.0,
            longitude = -122.0,
            typeRawValue = ContactType.REPEATER.raw,
        )
        val room = contact(name = "Room", keyByte = 5).copy(
            latitude = 37.0,
            longitude = -122.0,
            typeRawValue = ContactType.ROOM.raw,
        )
        val favorite = contact(name = "Fav", keyByte = 4).copy(
            latitude = 37.0,
            longitude = -122.0,
            isFavorite = true,
        )
        val chatNode = discovered(name = "ChatNode", keyByte = 3, radio = RADIO, latitude = 38.0, longitude = -122.0)
        val repeaterNode = discovered(
            name = "RepeaterNode",
            keyByte = 6,
            radio = RADIO,
            latitude = 45.0,
            longitude = -100.0,
        ).copy(typeRawValue = ContactType.REPEATER.raw)
        val contacts = listOf(chat, repeater, room, favorite)
        val nodes = listOf(chatNode, repeaterNode)
        val dropped = assertNotNull(focusedMapPin(MapFocusRequest(latitude = 10.0, longitude = 20.0)))

        data class Case(
            val label: String,
            val filter: MapFilterState,
            val pin: MapPoint? = null,
            val expectedIds: Set<String>,
            val expectedDiscoveredIds: Set<String>,
        )

        val cases = listOf(
            Case(
                label = "discovered on shows all located contacts and nodes",
                filter = MapFilterState(showDiscovered = true),
                expectedIds = setOf(chat, repeater, room, favorite).map { it.id.value }.toSet() +
                    setOf(chatNode, repeaterNode).map { it.id.value }.toSet(),
                expectedDiscoveredIds = setOf(chatNode.id.value, repeaterNode.id.value),
            ),
            Case(
                label = "chat off hides chat contact and discovered chat while keeping repeater, room, and dropped",
                filter = MapFilterState(showDiscovered = true, showChat = false, showRepeater = true, showRoom = true),
                pin = dropped,
                expectedIds = setOf(repeater.id.value, room.id.value, repeaterNode.id.value, dropped.id),
                expectedDiscoveredIds = setOf(repeaterNode.id.value),
            ),
            Case(
                label = "discovered off + chat off hides chat and all discovered nodes",
                filter = MapFilterState(showDiscovered = false, showChat = false, showRepeater = true, showRoom = true),
                expectedIds = setOf(repeater.id.value, room.id.value),
                expectedDiscoveredIds = emptySet(),
            ),
            Case(
                label = "favorites only keeps favorite contact and drops discovered nodes",
                filter = MapFilterState(favoritesOnly = true, showDiscovered = true),
                expectedIds = setOf(favorite.id.value),
                expectedDiscoveredIds = emptySet(),
            ),
        )

        val state = MapScreenState()
        val preferences = InMemoryPreferencesStore()
        state.reloadMapContacts(contactStore(contacts), RADIO) { it.message.orEmpty() }
        for (case in cases) {
            state.updateMapFilter(case.filter, preferences, this)
            val result = mapLoadPins(
                contacts = state.contactsById.values,
                discoveredSnapshot = nodes,
                activeRadio = RADIO,
                mapFilter = state.mapFilter,
                now = 1_000L,
                droppedPin = case.pin,
            )
            assertEquals(case.expectedIds, result.points.map { it.id }.toSet(), case.label)
            assertEquals(case.expectedDiscoveredIds, result.discovered.map { it.id.value }.toSet(), case.label)
            assertEquals(contacts.map { it.id.value }.toSet(), state.contactsById.keys, case.label)
            assertNull(state.loadError, case.label)
        }
    }

    @Test
    fun centerOnAllExcludesFilteredOutFarContacts() = runTest {
        val nearRepeater = contact(name = "Near", keyByte = 2).copy(
            latitude = 37.0,
            longitude = -122.0,
            typeRawValue = ContactType.REPEATER.raw,
        )
        val nearFav = contact(name = "Fav", keyByte = 4).copy(
            latitude = 37.0,
            longitude = -122.0,
            isFavorite = true,
        )
        val farChat = contact(name = "Far", keyByte = 3).copy(latitude = 45.0, longitude = -100.0)
        val cases = listOf(
            "type filter" to (MapFilterState(showChat = false, showRepeater = true, showRoom = true) to nearRepeater),
            "favorites filter" to (MapFilterState(favoritesOnly = true) to nearFav),
        )
        for ((label, pair) in cases) {
            val (filter, near) = pair
            val state = MapScreenState()
            val preferences = InMemoryPreferencesStore()
            state.updateMapFilter(filter, preferences, this)
            val loaded = mapLoadPins(
                contacts = listOf(near, farChat),
                discoveredSnapshot = emptyList(),
                activeRadio = RADIO,
                mapFilter = state.mapFilter,
                now = 1_000L,
                droppedPin = null,
            )
            state.centerAll(loaded.contactPoints, loaded.discoveredPoints, this, preferences)
            val region = assertNotNull(state.viewportRegion, label)
            assertEquals(near.latitude, region.center.latitude, label)
            assertEquals(near.longitude, region.center.longitude, label)
            assertTrue(
                abs(farChat.latitude - region.center.latitude) > region.spanLatDeg / 2 ||
                    abs(farChat.longitude - region.center.longitude) > region.spanLonDeg / 2,
                label,
            )
        }
    }

    @Test
    fun failedReloadKeepsTheErrorAndDropsTheChatPin() = runTest {
        val chat = contact(name = "Chat", keyByte = 1).copy(latitude = 37.0, longitude = -122.0)
        val repeater = contact(name = "Repeater", keyByte = 2).copy(
            latitude = 37.0,
            longitude = -122.0,
            typeRawValue = ContactType.REPEATER.raw,
        )
        val service = FailingContactFetch(listOf(chat, repeater))
        val fetch = service
        val state = MapScreenState()
        val preferences = InMemoryPreferencesStore()
        state.reloadMapContacts(service, RADIO) { error -> error.message.orEmpty() }
        val shown = mapLoadPins(
            contacts = state.contactsById.values,
            discoveredSnapshot = emptyList(),
            activeRadio = RADIO,
            mapFilter = state.mapFilter,
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(setOf(chat.id.value, repeater.id.value), shown.points.map { it.id }.toSet())
        assertNull(state.loadError)
        fetch.fail = true
        state.updateMapFilter(
            MapFilterState(showChat = false, showRepeater = true, showRoom = true),
            preferences,
            this,
        )
        state.reloadMapContacts(service, RADIO) { error -> error.message.orEmpty() }
        assertEquals(MapLoadError.ServiceMessage("db locked"), state.loadError)
        val hidden = mapLoadPins(
            contacts = state.contactsById.values,
            discoveredSnapshot = emptyList(),
            activeRadio = RADIO,
            mapFilter = state.mapFilter,
            now = 1_000L,
            droppedPin = null,
        )
        assertEquals(setOf(repeater.id.value), hidden.points.map { it.id }.toSet())
    }

    @Test
    fun discoveredRowsStayEmptyWithoutARadioOrTheToggle() {
        val ridge = discovered(name = "Ridge", keyByte = 2, radio = RADIO, latitude = 3.0, longitude = 4.0)
        val filter = MapFilterState(showDiscovered = true)
        assertEquals(
            emptyList(),
            discoveredRowsForRadio(
                listOf(ridge),
                RADIO,
                emptyList(),
                filter.copy(showDiscovered = false),
                now = 1_000L,
            ),
        )
        assertEquals(
            emptyList(),
            discoveredRowsForRadio(listOf(ridge), null, emptyList(), filter, now = 1_000L),
        )
    }

    @Test
    fun offlineStylesExplainNetworkAndCoverageWhenNoPackIsLoaded() {
        val online = mapStyleDisabledReasons(isNetworkAvailable = true, registry = null, viewportBounds = null)
        assertTrue(online.values.all { it == null })
        val offline = mapStyleDisabledReasons(isNetworkAvailable = false, registry = null, viewportBounds = null)
        assertEquals(MapStyleDisabledReason.NO_OFFLINE_COVERAGE, offline[MapStyleSelection.STANDARD])
        assertEquals(MapStyleDisabledReason.REQUIRES_NETWORK, offline[MapStyleSelection.SATELLITE])
        assertEquals(MapStyleDisabledReason.NO_OFFLINE_COVERAGE, offline[MapStyleSelection.TOPO])
    }

    @Test
    fun contactEventsReloadOnlyForThisRadioOrADeletion() {
        val advert = ContactServiceEvent.ContactAdvertisementApplied(RADIO, ByteArray(1))
        assertTrue(contactEventReloadsMap(advert, RADIO))
        assertFalse(contactEventReloadsMap(advert, OTHER_RADIO))
        assertTrue(contactEventReloadsMap(ContactServiceEvent.NodeDeleted, RADIO))
        assertFalse(contactEventReloadsMap(ContactServiceEvent.MessagesCleared(RADIO), RADIO))
    }

    @Test
    fun vContactCheckNeedsTheRadiosOwnKey() {
        val selfKey = ByteArray(32) { 0x11 }
        val derived = VContactIdentity.publicKey(selfKey)
        val contact = contact(name = "Ada", keyByte = 1).copy(publicKey = derived ?: ByteArray(0))
        assertFalse(mapContactIsVContact(contact, null))
        assertTrue(derived != null && mapContactIsVContact(contact, selfKey))
        assertFalse(mapContactIsVContact(contact, ByteArray(32) { 0x22 }))
    }

    @Test
    fun pointClicksChooseThePinThatWasHit() {
        val ada = contact(name = "Ada", keyByte = 1)
        val ridge = discovered(name = "Ridge", keyByte = 2, radio = RADIO, latitude = 3.0, longitude = 4.0)
        val state = MapScreenState()
        state.contactsById = mapOf(ada.id.value to ada)
        state.onMapPointClick(FOCUSED_PIN_ID, state.contactsById, mapOf(ridge.id.value to ridge))
        assertEquals(MapSelection.DroppedPin, state.selection)
        state.onMapPointClick(ada.id.value, state.contactsById, mapOf(ridge.id.value to ridge))
        assertEquals(MapSelection.ContactCallout(ada), state.selection)
        state.onMapPointClick(ridge.id.value, state.contactsById, mapOf(ridge.id.value to ridge))
        assertEquals(MapSelection.DiscoveredCallout(ridge), state.selection)
        state.onMapPointClick("missing", state.contactsById, mapOf(ridge.id.value to ridge))
        assertEquals(MapSelection.DiscoveredCallout(ridge), state.selection)
    }

    @Test
    fun droppingAPinReplacesDiscoveredDetail() {
        val ridge = discovered(name = "Ridge", keyByte = 2, radio = RADIO, latitude = 3.0, longitude = 4.0)
        val state = MapScreenState()
        state.selection = MapSelection.DiscoveredDetail(ridge)
        val coordinate = LatLng(5.0, 6.0)
        var dropped: LatLng? = null

        state.dropMapPin(coordinate) { latitude, longitude -> dropped = LatLng(latitude, longitude) }

        assertEquals(coordinate, dropped)
        assertEquals(MapSelection.DroppedPin, state.selection)
    }

    @Test
    fun dismissingACalloutAfterOpeningDetailsKeepsTheDetails() {
        val ada = contact(name = "Ada", keyByte = 1)
        val state = MapScreenState()
        state.onMapPointClick(ada.id.value, mapOf(ada.id.value to ada), emptyMap())
        val callout = state.selection!!
        val detail = MapSelection.ContactDetail(ada)

        state.selection = detail
        state.dismissSelection(callout)

        assertEquals(detail, state.selection)
        state.dismissSelection(detail)
        assertNull(state.selection)
    }

    @Test
    fun delayedMarkerTapCannotOpenAFilteredContact() {
        val ada = contact(name = "Ada", keyByte = 1)
        val state = MapScreenState()
        state.contactsById = mapOf(ada.id.value to ada)
        state.onMapPointClick(ada.id.value, emptyMap(), emptyMap())
        assertNull(state.selection)
    }

    @Test
    fun inboundHopsIncludeUnlocatedDuplicateContactsButStayRadioScoped() {
        val sameRadio = discovered(name = "Ada", keyByte = 1, radio = RADIO, latitude = 0.0, longitude = 0.0)
            .copy(inboundHopCount = 2)
        val otherRadio = sameRadio.copy(radioID = OTHER_RADIO, inboundHopCount = 5)
        assertEquals(listOf(2), mapInboundHops(listOf(sameRadio, otherRadio), RADIO).values.toList())
        assertEquals(emptyMap(), mapInboundHops(listOf(sameRadio, otherRadio), null))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun viewModelUiStateEmitsUpdatesForFilterStyleAndSelection() = runTest(UnconfinedTestDispatcher()) {
        val preferences = InMemoryPreferencesStore()
        val viewModel = MapScreenViewModel(preferences = preferences)
        val emissions = mutableListOf<MapUiState>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { emissions += it }
        }
        try {
            viewModel.state.mapStyle = MapStyleSelection.TOPO
            viewModel.state.showAdvancedFilters = true
            val nextFilter = MapFilterState(showChat = false)
            viewModel.state.updateMapFilter(nextFilter, preferences, this)
            viewModel.state.selection = MapSelection.DroppedPin

            val latest = emissions.last()
            assertEquals(MapStyleSelection.TOPO, latest.mapStyle)
            assertTrue(latest.showAdvancedFilters)
            assertEquals(nextFilter, latest.mapFilter)
            assertEquals(MapSelection.DroppedPin, latest.selection)
            assertTrue(emissions.size >= 4)
        } finally {
            collector.cancel()
        }
    }
}

private class FetchContactsStore(private val fetch: suspend (Uuid) -> List<ContactDto>) :
    ContactStore by unsupportedContactStore() {
    override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = fetch(radioID)
}

private fun unsupportedContactStore(): ContactStore = Proxy.newProxyInstance(
    ContactStore::class.java.classLoader,
    arrayOf(ContactStore::class.java),
) { _, method, _ ->
    throw UnsupportedOperationException("Unexpected ContactStore call: ${method.name}")
} as ContactStore

private class FailingContactFetch(private val contacts: List<ContactDto>) :
    ContactStore by unsupportedContactStore() {
    var fail: Boolean = false

    override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> {
        if (fail) error("db locked")
        return contacts
    }
}

private class OverlappingContactFetch(
    private val entered: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
    private val contacts: List<ContactDto>,
) : ContactStore by unsupportedContactStore() {
    private var fetches = 0

    override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> {
        fetches += 1
        if (fetches == 1) {
            entered.complete(Unit)
            release.await()
        }
        return contacts
    }
}

private const val SAVED_CAMERA_LATITUDE = 51.0
private const val SAVED_CAMERA_LONGITUDE = 0.0
private const val SAVED_CAMERA_SPAN_DEG = 0.5

private val RADIO: Uuid = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
private val OTHER_RADIO: Uuid = Uuid.normalized("A0000000-0000-0000-0000-000000000002")

private fun contact(name: String, keyByte: Int): ContactDto = testContactDto(
    id = Uuid.normalized("C0000000-0000-0000-0000-00000000000$keyByte"),
    radioID = RADIO,
    publicKey = ByteArray(32) { keyByte.toByte() },
    name = name,
    typeRawValue = ContactType.CHAT.raw,
    latitude = 1.0,
    longitude = 2.0,
)

private fun discovered(
    name: String,
    keyByte: Int,
    radio: Uuid,
    latitude: Double,
    longitude: Double,
): DiscoveredNodeRecord = DiscoveredNodeRecord(
    id = Uuid.normalized("D0000000-0000-0000-0000-00000000000$keyByte"),
    radioID = radio,
    publicKey = ByteArray(32) { keyByte.toByte() },
    name = name,
    typeRawValue = ContactType.CHAT.raw,
    lastHeardEpochSeconds = 1,
    latitude = latitude,
    longitude = longitude,
)
