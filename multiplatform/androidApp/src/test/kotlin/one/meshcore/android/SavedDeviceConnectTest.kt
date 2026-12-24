package one.meshcore.android

import android.Manifest
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.ui.OnboardingPermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeConfigDocumentPickWaiterTest {
    @Test
    fun synchronousResultHasExactlyOneOwner() = runTest {
        val waiter = NodeConfigDocumentPickWaiter<String>()
        var launches = 0
        val result = waiter.pick {
            launches += 1
            assertTrue(waiter.offer("selected"))
        }
        assertEquals("selected", result)
        assertEquals(1, launches)
        assertFalse(waiter.offer("duplicate"))
    }

    @Test
    fun synchronousNullSettlesTheReservation() = runTest {
        val waiter = NodeConfigDocumentPickWaiter<String>()
        assertNull(waiter.pick { assertTrue(waiter.offer(null)) })
        assertEquals("next", waiter.pick { waiter.offer("next") })
    }

    @Test
    fun delayedResultCompletesOnlyTheOriginalAwait() = runTest {
        val waiter = NodeConfigDocumentPickWaiter<String>()
        val original = async(start = CoroutineStart.UNDISPATCHED) { waiter.pick {} }
        assertFalse(original.isCompleted)
        assertTrue(waiter.offer("selected"))
        assertEquals("selected", original.await())
        assertFalse(waiter.offer("duplicate"))
    }

    @Test
    fun retiredValueCannotBeReassignedToAReplacement() = runTest {
        val waiter = NodeConfigDocumentPickWaiter<String>()
        val original = async(start = CoroutineStart.UNDISPATCHED) { waiter.pick {} }
        original.cancelAndJoin()
        var launches = 0
        assertTrue(runCatching { waiter.pick { launches += 1 } }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, launches)
        assertTrue(waiter.offer("retired"))
        val replacement = async(start = CoroutineStart.UNDISPATCHED) { waiter.pick { launches += 1 } }
        assertFalse(replacement.isCompleted)
        assertTrue(waiter.offer("fresh"))
        assertEquals("fresh", replacement.await())
        assertEquals(1, launches)
    }

    @Test
    fun retiredNullCannotCancelAReplacement() = runTest {
        val waiter = NodeConfigDocumentPickWaiter<String>()
        val original = async(start = CoroutineStart.UNDISPATCHED) { waiter.pick {} }
        original.cancelAndJoin()
        assertTrue(runCatching { waiter.pick { error("must not launch") } }.exceptionOrNull() is IllegalStateException)
        assertTrue(waiter.offer(null))
        val replacement = async(start = CoroutineStart.UNDISPATCHED) { waiter.pick {} }
        assertFalse(replacement.isCompleted)
        assertTrue(waiter.offer("fresh"))
        assertEquals("fresh", replacement.await())
    }

    @Test
    fun aFailedLaunchReleasesItsExactReservation() = runTest {
        val waiter = NodeConfigDocumentPickWaiter<String>()
        val failure = runCatching { waiter.pick { throw IllegalArgumentException("launch") } }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertFalse(waiter.offer("unclaimed"))
        assertEquals("fresh", waiter.pick { waiter.offer("fresh") })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationPublicationTest {
    @Test
    fun callerTimeoutPreservesExactlyOneOwnedPublication() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val ready = CompletableDeferred<Unit>()
        var posted = 0
        val failures = mutableListOf<Throwable>()
        val publication = NotificationPublication(scope, failures::add)
        try {
            val caller = async {
                publication.submit {
                    ready.await()
                    posted++
                }
            }
            runCurrent()
            advanceTimeBy(1_001)
            runCurrent()
            assertTrue(caller.isCompleted)
            assertEquals(0, posted)
            ready.complete(Unit)
            runCurrent()
            assertEquals(1, posted)
            assertTrue(failures.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun callerInterruptionDoesNotCancelOwnedPublication() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val ready = CompletableDeferred<Unit>()
        var posted = false
        val publication = NotificationPublication(scope, reportFailure = { throw AssertionError(it) })
        try {
            val caller = async {
                publication.submit {
                    ready.await()
                    posted = true
                }
            }
            runCurrent()
            caller.cancelAndJoin()
            ready.complete(Unit)
            runCurrent()
            assertTrue(posted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deferredFailureIsReportedAfterCallerTimeout() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val ready = CompletableDeferred<Unit>()
        val failure = IllegalStateException("posting failed")
        val failures = mutableListOf<Throwable>()
        val publication = NotificationPublication(scope, failures::add)
        try {
            val caller = async {
                publication.submit {
                    ready.await()
                    throw failure
                }
            }
            runCurrent()
            advanceTimeBy(1_001)
            runCurrent()
            caller.await()
            ready.complete(Unit)
            runCurrent()
            assertEquals(listOf(failure), failures)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun scopeTeardownCancelsQueuedPublication() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val ready = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val failures = mutableListOf<Throwable>()
        var posted = false
        val publication = NotificationPublication(scope, failures::add)
        val caller = async {
            publication.submit {
                try {
                    ready.await()
                    posted = true
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        runCurrent()
        advanceTimeBy(1_001)
        runCurrent()
        caller.await()
        scope.cancel()
        stopped.await()
        ready.complete(Unit)
        runCurrent()
        assertFalse(posted)
        assertTrue(failures.isEmpty())
    }
}

class PermissionDeterminationTest {
    private class FakeAskedStore(initial: Set<OnboardingPermission> = emptySet()) : AskedPermissionsStore {
        private val recorded = initial.toMutableSet()

        override fun asked(): Set<OnboardingPermission> = recorded.toSet()

        override fun markAsked(permission: OnboardingPermission) {
            recorded += permission
        }
    }

    private fun reader(
        store: FakeAskedStore = FakeAskedStore(),
        granted: Set<OnboardingPermission> = emptySet(),
        rationale: Set<OnboardingPermission> = emptySet(),
    ) = PermissionStateReader(
        store = store,
        isGranted = { it in granted },
        needsRationale = { it in rationale },
    )

    @Test
    fun aPermissionNobodyHasAskedAboutIsNotDetermined() {
        val state = reader().read()

        assertFalse(OnboardingPermission.LOCATION in state.determined)
        assertFalse(state.isGranted(OnboardingPermission.LOCATION))
    }

    @Test
    fun aRefusedPermissionIsDeterminedButNotGranted() {
        val store = FakeAskedStore()
        val reader = reader(store)

        reader.markAsked(OnboardingPermission.LOCATION)

        val state = reader.read()
        assertTrue("a refusal must count as answered", OnboardingPermission.LOCATION in state.determined)
        assertFalse(state.isGranted(OnboardingPermission.LOCATION))
    }

    @Test
    fun aRefusalSurvivesIntoTheNextLaunch() {
        val store = FakeAskedStore(setOf(OnboardingPermission.LOCATION, OnboardingPermission.NOTIFICATIONS))

        val state = reader(store).read()

        assertTrue(OnboardingPermission.LOCATION in state.determined)
        assertTrue(OnboardingPermission.NOTIFICATIONS in state.determined)
    }

    @Test
    fun theSystemRationaleFlagAloneDeterminesAPermission() {
        val state = reader(rationale = setOf(OnboardingPermission.BLUETOOTH)).read()

        assertTrue(OnboardingPermission.BLUETOOTH in state.determined)
        assertFalse(state.isGranted(OnboardingPermission.BLUETOOTH))
    }

    @Test
    fun aGrantMadeInSystemSettingsLandsOnTheNextRead() {
        val store = FakeAskedStore(setOf(OnboardingPermission.LOCATION))
        val refused = reader(store).read()
        assertFalse(refused.isGranted(OnboardingPermission.LOCATION))

        val afterSettings = reader(store, granted = setOf(OnboardingPermission.LOCATION)).read()

        assertTrue(afterSettings.isGranted(OnboardingPermission.LOCATION))
        assertTrue(OnboardingPermission.LOCATION in afterSettings.determined)
    }

    @Test
    fun aRevokeMadeInSystemSettingsDropsTheGrant() {
        val store = FakeAskedStore(setOf(OnboardingPermission.LOCATION))
        val store2 = FakeAskedStore(setOf(OnboardingPermission.LOCATION))
        assertTrue(reader(store, granted = setOf(OnboardingPermission.LOCATION)).read().granted.isNotEmpty())

        val afterRevoke = reader(store2).read()

        assertEquals(emptySet<OnboardingPermission>(), afterRevoke.granted)
        assertTrue("a revoked permission stays answered", OnboardingPermission.LOCATION in afterRevoke.determined)
    }
}

class PermissionSatisfactionTest {
    @Test
    fun locationAcceptsAnyGrantWhileBluetoothRequiresAllGrants() {
        assertTrue(isSatisfied(OnboardingPermission.LOCATION, listOf(false, true)))
        assertTrue(isSatisfied(OnboardingPermission.LOCATION, listOf(true, true)))
        assertFalse(isSatisfied(OnboardingPermission.LOCATION, listOf(false, false)))
        assertTrue(isSatisfied(OnboardingPermission.BLUETOOTH, listOf(true, true)))
        assertFalse(isSatisfied(OnboardingPermission.BLUETOOTH, listOf(true, false)))
    }

    @Test
    fun bluetoothManifestPermissionsSwitchAtApi31() {
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            bluetoothManifestPermissions(Build.VERSION_CODES.Q),
        )
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
            bluetoothManifestPermissions(Build.VERSION_CODES.S),
        )
    }
}
