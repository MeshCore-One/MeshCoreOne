package one.meshcore.connection

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.transport.BondLostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionUiStateTest {

    @Test
    fun showReadyToastBrieflySetsAndAutoHidesAfterTwoSeconds() = runTest {
        val ui = ConnectionUiState(this)
        ui.showReadyToastBriefly()
        assertTrue(ui.showReadyToast.value)

        advanceTimeBy(2.seconds)
        runCurrent()
        assertFalse(ui.showReadyToast.value)
    }

    @Test
    fun hideReadyToastClearsImmediately() = runTest {
        val ui = ConnectionUiState(this)
        ui.showReadyToastBriefly()
        ui.hideReadyToast()
        assertFalse(ui.showReadyToast.value)
    }

    @Test
    fun callingShowReadyToastBrieflyAgainResetsTheTimer() = runTest {
        val ui = ConnectionUiState(this)
        ui.showReadyToastBriefly()
        advanceTimeBy(1.5.seconds)
        runCurrent()

        ui.showReadyToastBriefly()
        assertTrue(ui.showReadyToast.value)

        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(ui.showReadyToast.value, "the reset timer has not elapsed yet")
    }

    @Test
    fun showSyncFailedPillSetsAndAutoHidesAfterSevenSeconds() = runTest {
        val ui = ConnectionUiState(this)
        ui.showSyncFailedPill()
        assertTrue(ui.syncFailedPillVisible.value)

        advanceTimeBy(7.seconds)
        runCurrent()
        assertFalse(ui.syncFailedPillVisible.value)
    }

    @Test
    fun hideSyncFailedPillClearsImmediately() = runTest {
        val ui = ConnectionUiState(this)
        ui.showSyncFailedPill()
        ui.hideSyncFailedPill()
        assertFalse(ui.syncFailedPillVisible.value)
    }

    @Test
    fun disconnectedPillShownAfterOneSecondOnUnexpectedDisconnect() = runTest {
        val ui = ConnectionUiState(this)
        ui.updateDisconnected(lastId = "device", suppress = false)
        assertFalse(ui.disconnectedPillVisible.value, "hidden during the 1s debounce")

        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(ui.disconnectedPillVisible.value)
    }

    @Test
    fun disconnectedPillNotShownWhenUserExplicitlyDisconnected() = runTest {
        val ui = ConnectionUiState(this)
        ui.updateDisconnected(lastId = "device", suppress = true)
        advanceUntilIdle()
        assertFalse(ui.disconnectedPillVisible.value)
    }

    @Test
    fun disconnectedPillNotShownWithoutALastConnectedDevice() = runTest {
        val ui = ConnectionUiState(this)
        ui.updateDisconnected(lastId = null, suppress = false)
        advanceUntilIdle()
        assertFalse(ui.disconnectedPillVisible.value)
    }

    @Test
    fun disconnectedPillHiddenWhenConnectionStarts() = runTest {
        val ui = ConnectionUiState(this)
        ui.updateDisconnected(lastId = "device", suppress = false)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(ui.disconnectedPillVisible.value)

        ui.hideDisconnectedPill()
        assertFalse(ui.disconnectedPillVisible.value)
    }

    @Test
    fun disconnectedPillDelayPreventsFlashDuringBriefReconnects() = runTest {
        val ui = ConnectionUiState(this)
        ui.updateDisconnected(lastId = "device", suppress = false)
        assertFalse(ui.disconnectedPillVisible.value)

        advanceTimeBy(0.5.seconds)
        runCurrent()
        ui.hideDisconnectedPill()

        advanceTimeBy(1.seconds)
        runCurrent()
        assertFalse(ui.disconnectedPillVisible.value)
    }

    @Test
    fun multipleSyncActivitiesKeepTheCountUntilAllEnd() = runTest {
        val ui = ConnectionUiState(this)
        ui.syncStarted()
        ui.syncStarted()
        assertEquals(2, ui.syncActivityCount.value)

        ui.syncEnded(succeeded = false, connectionState = RadioConnectionState.Syncing("device"))
        assertEquals(1, ui.syncActivityCount.value)
        ui.syncEnded(succeeded = false, connectionState = RadioConnectionState.Syncing("device"))
        assertEquals(0, ui.syncActivityCount.value)
    }

    @Test
    fun syncEndedGuardsAgainstDoubleDecrementBelowZero() = runTest {
        val ui = ConnectionUiState(this)
        ui.syncStarted()
        ui.syncEnded(succeeded = false, connectionState = RadioConnectionState.Syncing("device"))
        ui.syncEnded(succeeded = false, connectionState = RadioConnectionState.Syncing("device"))
        assertEquals(0, ui.syncActivityCount.value, "the extra end is ignored, not negative")
    }

    @Test
    fun completingAllSyncActivitySuccessfullyShowsTheReadyToast() = runTest {
        val ui = ConnectionUiState(this)
        ui.syncStarted()
        ui.syncEnded(succeeded = true, connectionState = RadioConnectionState.Ready("device"))
        assertTrue(ui.showReadyToast.value)
    }

    @Test
    fun completingSyncUnsuccessfullyDoesNotShowTheReadyToast() = runTest {
        val ui = ConnectionUiState(this)
        ui.syncStarted()
        ui.syncEnded(succeeded = false, connectionState = RadioConnectionState.Ready("device"))
        assertFalse(ui.showReadyToast.value)
    }

    @Test
    fun completingSyncWhileTheRadioIsStillSyncingDoesNotShowReady() = runTest {
        val ui = ConnectionUiState(this)
        ui.syncStarted()
        ui.syncEnded(succeeded = true, connectionState = RadioConnectionState.Syncing("device"))
        assertFalse(ui.showReadyToast.value)
    }

    @Test
    fun handleDisconnectResetsAllStateInASingleCall() = runTest {
        val ui = ConnectionUiState(this)
        ui.syncStarted()
        ui.syncStarted()
        ui.isNodeStorageFull = true
        ui.showReadyToastBriefly()

        ui.handleDisconnect(RadioConnectionState.Disconnected.Idle, null, shouldSuppressDisconnectedPill = false)

        assertEquals(0, ui.syncActivityCount.value)
        assertFalse(ui.isNodeStorageFull)
        assertFalse(ui.showReadyToast.value)
    }

    @Test
    fun handleDisconnectShowsTheDisconnectedPillWhenDeviceWasPaired() = runTest {
        val ui = ConnectionUiState(this)
        ui.handleDisconnect(RadioConnectionState.Disconnected.Idle, "device", shouldSuppressDisconnectedPill = false)

        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(ui.disconnectedPillVisible.value)
    }

    @Test
    fun handleDisconnectDoesNotShowTheDisconnectedPillWhenSuppressed() = runTest {
        val ui = ConnectionUiState(this)
        ui.handleDisconnect(RadioConnectionState.Disconnected.Idle, "device", shouldSuppressDisconnectedPill = true)
        advanceUntilIdle()
        assertFalse(ui.disconnectedPillVisible.value)
    }

    @Test
    fun defaultsHaveNoAlertAndNoFullStorageFlag() = runTest {
        val ui = ConnectionUiState(this)
        assertNull(ui.connectionAlert.value)
        assertFalse(ui.isNodeStorageFull)
    }

    private val testTarget = PairingTarget.Ble(BleMac.parse("AA:BB:CC:DD:EE:FF"))

    @Test
    fun presentPairingFailureAuthenticationSetsTheAuthenticationKind() = runTest {
        val ui = ConnectionUiState(this)
        ui.presentPairingFailure(PairingFailure.ConnectionFailed(testTarget, isAuthenticationFailure = true))

        val alert = assertIs<ConnectionAlert.Pairing>(ui.connectionAlert.value)
        assertEquals(testTarget, alert.target)
        assertEquals(PairingFailureKind.AUTHENTICATION, alert.kind)
        assertTrue(alert.kind.requiresBondRemoval)
    }

    @Test
    fun presentPairingFailureTransientSetsTheTransientKind() = runTest {
        val ui = ConnectionUiState(this)
        ui.presentPairingFailure(PairingFailure.ConnectionFailed(testTarget, isAuthenticationFailure = false))

        val alert = assertIs<ConnectionAlert.Pairing>(ui.connectionAlert.value)
        assertEquals(PairingFailureKind.TRANSIENT, alert.kind)
        assertFalse(alert.kind.requiresBondRemoval, "a transient failure must keep the non-destructive path")
    }

    @Test
    fun freshPairingAuthenticationFailureIsPinRejected() = runTest {
        val ui = ConnectionUiState(this)
        ui.presentFreshPairingFailure(PairingFailure.ConnectionFailed(testTarget, isAuthenticationFailure = true))

        val alert = assertIs<ConnectionAlert.Pairing>(ui.connectionAlert.value)
        assertEquals(PairingFailureKind.PIN_REJECTED, alert.kind)
        assertTrue(alert.kind.requiresBondRemoval)
    }

    @Test
    fun presentConnectionFailureClearsPairingStateSetByAPriorPairingFailure() = runTest {
        val ui = ConnectionUiState(this)
        ui.presentPairingFailure(PairingFailure.ConnectionFailed(testTarget, isAuthenticationFailure = true))
        assertIs<ConnectionAlert.Pairing>(ui.connectionAlert.value)

        ui.presentConnectionFailure("generic")

        val alert = assertIs<ConnectionAlert.Generic>(ui.connectionAlert.value)
        assertEquals("generic", alert.message)
    }

    @Test
    fun savedDeviceAuthenticationFailureRoutesToGuidedRePair() = runTest {
        val ui = ConnectionUiState(this)
        ui.presentSavedDeviceConnectFailure(testTarget, SavedDeviceConnectError.AuthenticationFailed)

        val alert = assertIs<ConnectionAlert.Pairing>(ui.connectionAlert.value)
        assertEquals(PairingFailureKind.AUTHENTICATION, alert.kind)
    }

    @Test
    fun classifySavedDeviceConnectErrorPresentsSavedDeviceConnectFailure() {
        assertEquals(
            SavedDeviceConnectError.AuthenticationFailed,
            classifySavedDeviceConnectError(BondLostException("bond")),
        )
        assertEquals(
            SavedDeviceConnectError.Other(null),
            classifySavedDeviceConnectError(IllegalStateException("kable")),
        )
    }

    @Test
    fun dismissAlertClearsIt() = runTest {
        val ui = ConnectionUiState(this)
        ui.presentConnectionFailure("boom")
        ui.dismissAlert()
        assertNull(ui.connectionAlert.value)
    }

    @Test
    fun clearPairingFailureDropsOnlyAPairingAlert() = runTest {
        val ui = ConnectionUiState(this)
        ui.presentPairingFailure(PairingFailure.ConnectionFailed(testTarget, isAuthenticationFailure = true))
        ui.clearPairingFailure()
        assertNull(ui.connectionAlert.value)

        ui.presentConnectionFailure("generic")
        ui.clearPairingFailure()
        val leftover = assertIs<ConnectionAlert.Generic>(ui.connectionAlert.value)
        assertEquals("generic", leftover.message)
    }

    @Test
    fun removeAndRetryRequestsTheConnectPickerUntilConsumed() = runTest {
        val ui = ConnectionUiState(this)
        assertFalse(ui.shouldShowConnectPicker.value)
        ui.requestConnectPicker()
        assertTrue(ui.shouldShowConnectPicker.value)
        ui.consumeConnectPicker()
        assertFalse(ui.shouldShowConnectPicker.value)
    }

    @Test
    fun removeAndRetryStartsCompanionPairingOnceTheSheetConsumesIt() = runTest {
        val ui = ConnectionUiState(this)
        assertFalse(ui.consumeCompanionPairingOnPicker())
        ui.requestConnectPicker()
        assertTrue(ui.consumeCompanionPairingOnPicker())
        assertFalse(ui.consumeCompanionPairingOnPicker())
    }

    @Test
    fun restartingTimedPillsIgnoresStaleTimerCompletion() = runTest {
        val ui = ConnectionUiState(this)

        ui.showReadyToastBriefly()
        advanceTimeBy(1.5.seconds)
        runCurrent()
        ui.showReadyToastBriefly()
        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(ui.showReadyToast.value)

        ui.showSyncFailedPill()
        advanceTimeBy(5.seconds)
        runCurrent()
        ui.showSyncFailedPill()
        advanceTimeBy(3.seconds)
        runCurrent()
        assertTrue(ui.syncFailedPillVisible.value)

        ui.updateDisconnected(lastId = "device", suppress = false)
        advanceTimeBy(500.milliseconds)
        runCurrent()
        ui.updateDisconnected(lastId = null, suppress = false)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertFalse(ui.disconnectedPillVisible.value)
    }

    private fun ConnectionUiState.updateDisconnected(lastId: String?, suppress: Boolean) = updateDisconnectedPillState(
        RadioConnectionState.Disconnected.Idle,
        lastId,
        shouldSuppressDisconnectedPill = suppress,
    )
}
