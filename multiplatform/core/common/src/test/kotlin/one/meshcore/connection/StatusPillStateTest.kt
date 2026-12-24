package one.meshcore.connection

import kotlin.test.Test
import kotlin.test.assertEquals

class StatusPillStateTest {
    private fun pill(
        syncFailedPillVisible: Boolean = false,
        syncActivityCount: Int = 0,
        connectionState: RadioConnectionState = RadioConnectionState.Disconnected.Idle,
        showReadyToast: Boolean = false,
        disconnectedPillVisible: Boolean = false,
    ): StatusPillState = statusPillState(
        StatusPillInputs(
            syncFailedPillVisible = syncFailedPillVisible,
            syncActivityCount = syncActivityCount,
            connectionState = connectionState,
            showReadyToast = showReadyToast,
            disconnectedPillVisible = disconnectedPillVisible,
        ),
    )

    @Test
    fun failedStateTakesHighestPriority() {
        val state = pill(syncFailedPillVisible = true, syncActivityCount = 1, showReadyToast = true)
        assertEquals(StatusPillState.Failed, state)
    }

    @Test
    fun syncingTakesPriorityOverReadyAndConnecting() {
        assertEquals(StatusPillState.Syncing, pill(syncActivityCount = 1, showReadyToast = true))
        assertEquals(StatusPillState.Syncing, pill(connectionState = RadioConnectionState.Syncing("AA:BB")))
    }

    @Test
    fun readyToastDoesNotCoverConnecting() {
        val state = pill(
            connectionState = RadioConnectionState.Connecting("AA:BB"),
            showReadyToast = true,
            disconnectedPillVisible = true,
        )
        assertEquals(StatusPillState.Connecting, state)
    }

    @Test
    fun connectingAndReconnectingAndWaitingProjectDirectlyFromRadioConnectionState() {
        assertEquals(
            StatusPillState.Connecting,
            pill(connectionState = RadioConnectionState.Connecting("AA:BB", isReconnecting = false)),
        )
        assertEquals(
            StatusPillState.Reconnecting,
            pill(connectionState = RadioConnectionState.Connecting("AA:BB", isReconnecting = true, attempt = 1)),
        )
        assertEquals(
            StatusPillState.WaitingToReconnect,
            pill(connectionState = RadioConnectionState.Disconnected.Waiting),
        )
    }

    @Test
    fun disconnectedShowsWhenOnlyTheDisconnectedPillIsVisible() {
        assertEquals(StatusPillState.Disconnected, pill(disconnectedPillVisible = true))
    }

    @Test
    fun hiddenWhenNoConditionsMet() {
        assertEquals(StatusPillState.Hidden, pill())
    }

    @Test
    fun readyToastWaitsUntilTheConnectionIsUsable() {
        assertEquals(
            StatusPillState.Syncing,
            pill(connectionState = RadioConnectionState.Syncing("AA:BB"), showReadyToast = true),
        )
        assertEquals(
            StatusPillState.Ready,
            pill(connectionState = RadioConnectionState.Ready("AA:BB"), showReadyToast = true),
        )
    }
}
