package one.meshcore

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

class RunReportingExceptionTest {
    @Test
    fun successReturnsTheBlockResult() = runTest {
        val result = runReportingException(onFailure = { "failed" }) { "ok" }

        assertEquals("ok", result)
    }

    @Test
    fun exceptionReturnsTheFailureResult() = runTest {
        val error = IllegalStateException("parse")
        var reported: Exception? = null

        val result = runReportingException(
            onFailure = { failure ->
                reported = failure
                "failed"
            },
        ) {
            throw error
        }

        assertSame(error, reported)
        assertEquals("failed", result)
    }

    @Test
    fun cancellationPropagatesUnchanged() = runTest {
        val cancellation = CancellationException("stopped")
        var reported = false

        val thrown = assertFailsWith<CancellationException> {
            runReportingException(onFailure = {
                reported = true
            }) { throw cancellation }
        }

        assertSame(cancellation, thrown)
        assertFalse(reported)
    }

    @Test
    fun errorPropagatesUnchanged() = runTest {
        val failure = ProbeError("full")
        var reported = false

        val thrown = assertFailsWith<ProbeError> {
            runReportingException<Unit>(onFailure = { reported = true }) { throw failure }
        }

        assertSame(failure, thrown)
        assertFalse(reported)
    }

    @Test
    fun failureCallbackThrowPropagates() = runTest {
        val failure = IllegalStateException("report")

        val thrown = assertFailsWith<IllegalStateException> {
            runReportingException<Unit>(onFailure = { throw failure }) {
                throw IllegalArgumentException("original")
            }
        }

        assertSame(failure, thrown)
    }

    @Test
    fun exceptionFallbackLetsAnErrorPropagate() = runTest {
        val failure = ProbeError("full")
        var usedFallback = false

        val thrown = assertFailsWith<ProbeError> {
            runExceptionFallback(onFailure = {
                usedFallback = true
                "failed"
            }) { throw failure }
        }

        assertSame(failure, thrown)
        assertFalse(usedFallback)
    }

    @Test
    fun exceptionFallbackPropagatesCancellationUnchanged() = runTest {
        val cancellation = CancellationException("stopped")
        var usedFallback = false

        val thrown = assertFailsWith<CancellationException> {
            runExceptionFallback(onFailure = {
                usedFallback = true
                "failed"
            }) { throw cancellation }
        }

        assertSame(cancellation, thrown)
        assertFalse(usedFallback)
    }

    @Test
    fun exceptionFallbackUsesTheCallersResult() = runTest {
        val result = runExceptionFallback(onFailure = { "unavailable" }) {
            throw IllegalStateException("store unavailable")
        }

        assertEquals("unavailable", result)
    }

    @Test
    fun exceptionFallbackLetsUnsupportedOperationPropagate() = runTest {
        val failure = UnsupportedOperationException("missing contract")
        var usedFallback = false

        val thrown = assertFailsWith<UnsupportedOperationException> {
            runExceptionFallback(onFailure = {
                usedFallback = true
                "failed"
            }) { throw failure }
        }

        assertSame(failure, thrown)
        assertFalse(usedFallback)
    }

    @Test
    fun suspendRunCatchingCapturesErrorsAndPropagatesCancellation() = runTest {
        val failure = ProbeError("boom")
        assertSame(failure, suspendRunCatching<Unit> { throw failure }.exceptionOrNull())

        val cancellation = CancellationException("cancelled")
        val thrown = assertFailsWith<CancellationException> {
            suspendRunCatching { throw cancellation }
        }
        assertSame(cancellation, thrown)
    }

    @Test
    fun suspendRunCatchingExceptionPropagatesErrorsAndCapturesExceptions() = runTest {
        val ex = IllegalStateException("recoverable")
        assertSame(ex, suspendRunCatchingException<Unit> { throw ex }.exceptionOrNull())

        val err = ProbeError("fatal")
        val thrown = assertFailsWith<ProbeError> {
            suspendRunCatchingException { throw err }
        }
        assertSame(err, thrown)
    }
}

private class ProbeError(message: String) : Error(message)
