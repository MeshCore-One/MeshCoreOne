package one.meshcore.ui

import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.StatusPillState
import one.meshcore.connection.TransportType
import one.meshcore.core.resources.R
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessibilityAnnouncementsTest {

    @Test
    fun losingAnEstablishedLinkAnnounces() {
        assertTrue(
            isConnectionLost(RadioConnectionState.Ready("d"), RadioConnectionState.Disconnected.Idle),
            "A ready radio dropping must announce the loss",
        )
        assertTrue(
            isConnectionLost(RadioConnectionState.Syncing("d"), RadioConnectionState.Disconnected.Idle),
            "A syncing radio dropping must announce the loss",
        )
    }

    @Test
    fun anAutoReconnectAnnouncesTheLossItIsRecoveringFrom() {
        assertTrue(
            isConnectionLost(
                RadioConnectionState.Syncing("d"),
                RadioConnectionState.Connecting("d", isReconnecting = true, attempt = 1),
            ),
            "Reconnecting loses the active session services",
        )
    }

    @Test
    fun aLinkComingUpAnnouncesItself() {
        assertTrue(
            isDeviceReconnected(RadioConnectionState.Connecting("d"), RadioConnectionState.Syncing("d")),
            "Entering connected state announces recovery",
        )
        assertTrue(
            isDeviceReconnected(RadioConnectionState.Disconnected.Idle, RadioConnectionState.Ready("d")),
            "Coming back from a drop must announce the recovery",
        )
    }

    @Test
    fun stayingConnectedAnnouncesNothing() {
        assertFalse(
            isDeviceReconnected(RadioConnectionState.Syncing("d"), RadioConnectionState.Ready("d")),
            "Sync finishing is not a new link",
        )
        assertFalse(
            isDeviceReconnected(RadioConnectionState.Disconnected.Idle, RadioConnectionState.Connecting("d")),
            "An attempt in flight has no services yet",
        )
    }

    @Test
    fun aConnectAttemptThatNeverLandedIsSilent() {
        assertFalse(
            isConnectionLost(RadioConnectionState.Connecting("d"), RadioConnectionState.Disconnected.Idle),
            "A failed connect never had services",
        )
        assertFalse(
            isConnectionLost(RadioConnectionState.Disconnected.Idle, RadioConnectionState.Disconnected.Idle),
            "Staying disconnected is not a loss",
        )
    }

    @Test
    fun progressingThroughTheConnectedRungsIsSilent() {
        assertFalse(
            isConnectionLost(RadioConnectionState.Syncing("d"), RadioConnectionState.Ready("d")),
            "Sync completing is not a loss",
        )
    }

    @Test
    fun aListOpeningOverCachedRowsAnnouncesOnlyWhenARadioIsKnown() {
        assertTrue(
            shouldAnnounceCachedData(RadioConnectionState.Disconnected.Idle, hasKnownRadio = true),
            "Disconnected with a paired radio means the rows on screen are frozen",
        )
        assertFalse(
            shouldAnnounceCachedData(RadioConnectionState.Disconnected.Idle, hasKnownRadio = false),
            "A first run with nothing paired has no cached data to warn about",
        )
    }

    @Test
    fun aListOpeningOnALiveRadioIsSilent() {
        assertFalse(
            shouldAnnounceCachedData(RadioConnectionState.Ready("d"), hasKnownRadio = true),
            "A ready radio is feeding the list, so nothing is cached",
        )
        assertFalse(
            shouldAnnounceCachedData(RadioConnectionState.Connecting("d"), hasKnownRadio = true),
            "A connect in flight is not disconnected",
        )
    }

    @Test
    fun aRoomComingBackAnnouncesOnceOnTheRisingEdge() {
        assertTrue(isRoomReconnected(previouslyConnected = false, isConnected = true))
        assertFalse(isRoomReconnected(previouslyConnected = true, isConnected = true))
    }

    @Test
    fun openingAnAlreadyConnectedRoomIsSilent() {
        assertFalse(isRoomReconnected(previouslyConnected = true, isConnected = false))
        assertFalse(isRoomReconnected(previouslyConnected = false, isConnected = false))
    }

    @Test
    fun theFailedPillSpeaksTheFullAnnouncementNotTheShortLabel() {
        assertEquals(
            R.string.localizable_accessibility_connection_sync_failed_disconnecting,
            StatusPillState.Failed.announcementResource(),
        )
    }

    @Test
    fun theProgressRungsDoNotInterrupt() {
        listOf(
            StatusPillState.Connecting,
            StatusPillState.Syncing,
            StatusPillState.Ready,
            StatusPillState.Disconnected,
        ).forEach {
            assertNull(it.announcementResource(), "$it must not interrupt the screen reader")
        }
    }

    @Test
    fun theHiddenPillSaysNothing() {
        assertNull(StatusPillState.Hidden.announcementResource())
    }

    @Test
    fun connectionStatusLabelMatchesWifiTransportWhenActive() {
        listOf(
            RadioConnectionState.Connecting("d"),
            RadioConnectionState.Syncing("d"),
            RadioConnectionState.Ready("d"),
        ).forEach { state ->
            assertEquals(
                R.string.android_connection_status_wifi_accessibility_label,
                connectionStatusAccessibilityLabelResource(state, TransportType.WIFI),
            )
        }
    }

    @Test
    fun connectionStatusLabelMatchesBluetoothTransportWhenActive() {
        listOf(
            RadioConnectionState.Connecting("d"),
            RadioConnectionState.Syncing("d"),
            RadioConnectionState.Ready("d"),
        ).forEach { state ->
            assertEquals(
                R.string.settings_ble_status_accessibility_label,
                connectionStatusAccessibilityLabelResource(state, TransportType.BLUETOOTH),
            )
        }
    }

    @Test
    fun connectionStatusLabelIsTransportNeutralWhenDisconnected() {
        listOf(TransportType.WIFI, TransportType.BLUETOOTH, null).forEach { transport ->
            assertEquals(
                R.string.android_connection_status_accessibility_label,
                connectionStatusAccessibilityLabelResource(RadioConnectionState.Disconnected.Idle, transport),
            )
        }
    }

    @Test
    fun connectionStatusLabelIsTransportNeutralWhenTransportUnknown() {
        listOf(
            RadioConnectionState.Connecting("d"),
            RadioConnectionState.Syncing("d"),
            RadioConnectionState.Ready("d"),
        ).forEach { state ->
            assertEquals(
                R.string.android_connection_status_accessibility_label,
                connectionStatusAccessibilityLabelResource(state, null),
            )
        }
    }
}
