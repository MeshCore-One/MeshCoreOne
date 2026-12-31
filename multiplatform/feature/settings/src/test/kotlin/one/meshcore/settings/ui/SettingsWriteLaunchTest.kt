package one.meshcore.settings.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsWriteLaunchTest {
    @Test
    fun aWriteClearsErrorTogglesBusyAndRunsCommit() = runTest {
        val h = WriteHarness()
        val scope = writeScope()
        scope.launchAppliedSettingsWrite(
            callbacks = h.host,
            onBusy = { h.busy += it },
            onApplied = { h.applied += it },
            retry = {},
        ) {
            h.writes += 1
        }
        advanceUntilIdle()

        assertEquals(1, h.writes)
        assertEquals(listOf(false, true), h.applied)
        assertEquals(listOf<String?>(null), h.errors)
        assertFalse(h.alert.isPresented)
        assertEquals(listOf(true, false), h.busy)
    }

    @Test
    fun inFlightGuardSkipsSecondWrite() = runTest {
        val h = WriteHarness()
        writeScope().launchSettingsWrite(
            callbacks = h.host,
            inFlight = true,
            onBusy = { h.busy += it },
            onRetry = {},
        ) {
            h.writes += 1
        }
        advanceUntilIdle()

        assertEquals(0, h.writes)
        assertTrue(h.busy.isEmpty())
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun aNonRetryableFailureReportsErrorWithoutShowingAlert() = runTest {
        val h = WriteHarness()
        writeScope().launchSettingsWrite(
            callbacks = h.host,
            onBusy = { h.busy += it },
            onRetry = {},
        ) {
            throw IllegalArgumentException("bad value")
        }
        advanceUntilIdle()

        assertEquals(listOf(null, "bad value"), h.errors)
        assertFalse(h.alert.isPresented)
        assertEquals(listOf(true, false), h.busy)
    }

    @Test
    fun aRetryableFailureShowsAlertAndMaxRetriesNotifiesHost() = runTest {
        val h = WriteHarness()
        val scope = writeScope()
        fun runOnce() {
            scope.launchSettingsWrite(
                callbacks = h.host,
                onBusy = { h.busy += it },
                onRetry = ::runOnce,
            ) {
                throw IllegalStateException("No radio connected")
            }
        }
        runOnce()
        advanceUntilIdle()

        assertTrue(h.alert.isPresented)
        assertEquals("No radio connected", h.alert.message)
        assertEquals(listOf<String?>(null), h.errors)
        h.alert.retry()
        advanceUntilIdle()
        h.alert.retry()
        advanceUntilIdle()
        assertTrue(h.alert.isMaxRetriesExceeded)
        h.alert.acknowledgeMax()
        assertEquals(1, h.maxRetriesCalls)
    }

    @Test
    fun cancellationPropagatesAndClearsBusy() = runTest {
        val cancelled = CancellationException("superseded")
        val h = WriteHarness()
        val scope = writeScope()
        scope.launchSettingsWrite(
            callbacks = h.host,
            onBusy = { h.busy += it },
            onRetry = {},
        ) {
            throw cancelled
        }
        val child = scope.coroutineContext[Job]!!.children.single()
        var cause: Throwable? = null
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertEquals(listOf<String?>(null), h.errors)
        assertFalse(h.alert.isPresented)
        assertEquals(listOf(true, false), h.busy)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.writeScope(): CoroutineScope = CoroutineScope(
    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> },
)

private class WriteHarness {
    val alert = RetryAlertState()
    val errors = mutableListOf<String?>()
    val busy = mutableListOf<Boolean>()
    val applied = mutableListOf<Boolean>()
    var writes = 0
    var maxRetriesCalls = 0
    val host = SettingsWriteHost(
        retryAlert = alert,
        onError = { errors += it },
        settingsErrorText = { it.message ?: "settings failed" },
        onMaxRetriesExceeded = { maxRetriesCalls += 1 },
    )
}
