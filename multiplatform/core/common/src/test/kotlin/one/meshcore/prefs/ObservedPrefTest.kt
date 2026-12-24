package one.meshcore.prefs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ObservedPrefTest {
    @Test
    fun writeFailureClearsPendingSoExternalEmissionsContinueUpdatingState() = runTest {
        val writeErrors = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, err ->
                writeErrors += err
            },
        )
        try {
            val backing = MutableStateFlow("a")
            val pref = ObservedPref(
                initial = "a",
                scope = scope,
                flow = backing,
            ) { next ->
                if (next == "bad") throw IOException("disk full")
                backing.value = next
            }
            runCurrent()

            pref.set("bad")
            runCurrent()
            assertEquals(1, writeErrors.size)

            backing.value = "restored"
            runCurrent()
            assertEquals("restored", pref.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun settingCurrentValueWithDistinctFlowDoesNotBlockFutureExternalEmissions() = runTest {
        val backing = MutableStateFlow("same")
        val pref = ObservedPref(
            initial = "same",
            scope = backgroundScope,
            flow = backing,
        ) { next ->
            backing.value = next
        }
        runCurrent()

        pref.set("same")
        runCurrent()

        backing.value = "external"
        runCurrent()
        assertEquals("external", pref.state.value)
    }

    @Test
    fun concurrentSetAndExternalRestoreResolvesLatestWriteWithoutStaleRollback() = runTest {
        val writeErrors = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, err ->
                writeErrors += err
            },
        )
        try {
            val backing = MutableStateFlow("init")
            val gate = CompletableDeferred<Unit>()
            var failWrite = false
            val pref = ObservedPref(
                initial = "init",
                scope = scope,
                flow = backing,
            ) { next ->
                if (next == "first") gate.await()
                if (failWrite) throw IOException("aborted")
                backing.value = next
            }
            runCurrent()

            pref.set("first")
            runCurrent()
            backing.value = "external"
            runCurrent()
            assertEquals("first", pref.state.value)

            failWrite = true
            gate.complete(Unit)
            runCurrent()
            assertEquals(1, writeErrors.size)

            backing.value = "restored"
            runCurrent()
            assertEquals("restored", pref.state.value)
        } finally {
            scope.cancel()
        }
    }
}
