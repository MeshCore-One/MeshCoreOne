package one.meshcore.onboarding

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.RadioConnectionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnboardingCompanionPairingTest {
    @Test
    fun missingDemoStoreStartsDisabled() {
        val live = MutableStateFlow(true)
        assertEquals(live, demoModeEnabledState(live))
        assertEquals(false, demoModeEnabledState(null).value)
    }

    @Test
    fun connectingSkipsASecondPairingAttempt() = runBlocking {
        val calls = mutableListOf<String>()
        startOnboardingCompanionPairing(
            attempt = OnboardingPairAttempt(),
            busy = true,
            stopScan = { calls += "stop" },
            setPairing = { calls += "pairing:$it" },
            scope = this,
            session = {
                calls += "session"
                pairing(calls)
            },
        )
        completeFreshOnboardingPairing(
            attempt = OnboardingPairAttempt(),
            busy = true,
            setPairingInProgress = { calls += "progress" },
            setPairing = { calls += "pairing:$it" },
            stopScan = { calls += "stop" },
            scope = this,
            session = {
                calls += "session"
                pairing(calls)
            },
        )
        assertTrue(calls.isEmpty())
    }

    @Test
    fun leftoversWaitAndAMissingChooserScansInApp() = runBlocking {
        val calls = mutableListOf<String>()
        val pairingValues = mutableListOf<Boolean>()
        startOnboardingCompanionPairing(
            attempt = OnboardingPairAttempt(),
            busy = false,
            stopScan = { calls += "stop" },
            setPairing = { pairingValues += it },
            scope = this,
            session = { pairing(calls, associations = listOf(CompanionAssociation("aa", "Ada"))) },
        )
        yield()
        assertEquals(listOf("stop", "pending"), calls.toList())
        assertEquals(listOf(true, false), pairingValues.toList())
        calls.clear()
        pairingValues.clear()
        startOnboardingCompanionPairing(
            attempt = OnboardingPairAttempt(),
            busy = false,
            stopScan = { calls += "stop" },
            setPairing = { pairingValues += it },
            scope = this,
            session = { pairing(calls, companionAvailable = false) },
        )
        yield()
        assertEquals(listOf("stop", "progress", "scan"), calls.toList())
        assertEquals(listOf(true, false), pairingValues.toList())
    }

    @Test
    fun companionResultsConnectOrScan() = runBlocking {
        val calls = mutableListOf<String>()
        val scanRequests = mutableListOf<Boolean>()
        consumeOnboardingCompanionResult(
            pairing(calls, scanRequests = scanRequests),
            CompanionAssociateResult.Associated(CompanionAssociation("aa", "Ada")),
        )
        assertEquals(listOf("connect:aa"), calls.toList())
        calls.clear()
        consumeOnboardingCompanionResult(pairing(calls), CompanionAssociateResult.Cancelled)
        assertEquals(listOf("cancelled"), calls.toList())
        calls.clear()
        consumeOnboardingCompanionResult(
            pairing(calls, scanRequests = scanRequests),
            CompanionAssociateResult.Unavailable,
        )
        assertEquals(listOf("scan"), calls.toList())
        assertEquals(listOf(true), scanRequests.toList())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun deniedBluetoothPermissionClearsProgressAndScansWithoutRePrompting() = runTest {
        val calls = mutableListOf<String>()
        val progress = mutableListOf<Boolean>()
        val scanRequests = mutableListOf<Boolean>()
        coroutineScope {
            startOnboardingCompanionPairing(
                attempt = OnboardingPairAttempt(),
                busy = false,
                stopScan = {},
                setPairing = {},
                scope = this,
            ) {
                pairing(
                    calls = calls,
                    bluetoothGranted = false,
                    requestBluetoothResult = false,
                    progressValues = progress,
                    scanRequests = scanRequests,
                )
            }
        }
        advanceUntilIdle()
        assertEquals(listOf(true, false), progress)
        assertEquals(listOf(false), scanRequests)
        assertEquals(listOf("progress", "bluetooth", "progress", "scan"), calls.toList())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun grantedBluetoothPermissionAwaitsBeforeAssociating() = runTest {
        val calls = mutableListOf<String>()
        val associateResult = CompanionAssociateResult.Associated(CompanionAssociation("AA:BB:CC:DD:EE:FF", "Ada"))
        coroutineScope {
            startOnboardingCompanionPairing(
                attempt = OnboardingPairAttempt(),
                busy = false,
                stopScan = {},
                setPairing = {},
                scope = this,
            ) {
                pairing(
                    calls = calls,
                    bluetoothGranted = false,
                    requestBluetoothResult = true,
                    associateResult = associateResult,
                )
            }
        }
        advanceUntilIdle()
        assertEquals(listOf("progress", "bluetooth", "associate", "connect:AA:BB:CC:DD:EE:FF"), calls.toList())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun startSetsPairingSynchronouslyAndRejectsDuplicateTap() = runTest {
        val attempt = OnboardingPairAttempt()
        val pairingValues = mutableListOf<Boolean>()
        val sessionCalls = mutableListOf<String>()
        val associateGate = CompletableDeferred<CompanionAssociateResult>()
        coroutineScope {
            startOnboardingCompanionPairing(
                attempt = attempt,
                busy = false,
                stopScan = {},
                setPairing = { pairingValues += it },
                scope = this,
            ) {
                sessionCalls += "first"
                pairing(
                    calls = sessionCalls,
                    associateBlock = { associateGate.await() },
                )
            }
            assertEquals(listOf(true), pairingValues)
            startOnboardingCompanionPairing(
                attempt = attempt,
                busy = false,
                stopScan = {},
                setPairing = { pairingValues += it },
                scope = this,
            ) {
                sessionCalls += "second"
                pairing(sessionCalls)
            }
            associateGate.complete(CompanionAssociateResult.Cancelled)
        }
        advanceUntilIdle()
        assertEquals(listOf("first", "progress", "cancelled"), sessionCalls)
        assertEquals(listOf(true, false), pairingValues)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun associatedSetsConnectingSynchronouslyBeforePairingClears() = runTest {
        val attempt = OnboardingPairAttempt()
        val timeline = mutableListOf<String>()
        val connectGate = CompletableDeferred<Boolean>()
        coroutineScope {
            startOnboardingCompanionPairing(
                attempt = attempt,
                busy = false,
                stopScan = {},
                setPairing = { timeline += "pairing:$it" },
                scope = this,
            ) {
                pairing(
                    calls = mutableListOf(),
                    associateResult = CompanionAssociateResult.Associated(
                        CompanionAssociation("AA:BB:CC:DD:EE:FF", "Ada"),
                    ),
                    onConnectOverride = {
                        attempt.token += 1
                        val token = attempt.token
                        attempt.job = launchPairConnect(
                            scope = this,
                            connect = { connectGate.await() },
                            onSuccess = {},
                            setConnecting = { timeline += "connecting:$it" },
                            attempt = token,
                            currentAttempt = { attempt.token },
                        )
                    },
                )
            }
            advanceUntilIdle()
            assertEquals(listOf("pairing:true", "connecting:true", "pairing:false"), timeline)
            connectGate.complete(false)
        }
        advanceUntilIdle()
        assertEquals(
            listOf("pairing:true", "connecting:true", "pairing:false", "connecting:false"),
            timeline,
        )
    }

    @Test
    fun cancelWhilePairingCancelsChooserWithoutDisconnecting() = runBlocking {
        val calls = mutableListOf<String>()
        val pairingValues = mutableListOf<Boolean>()
        val attempt = OnboardingPairAttempt()
        val started = CompletableDeferred<Unit>()
        startOnboardingCompanionPairing(
            attempt = attempt,
            busy = false,
            stopScan = {},
            setPairing = { pairingValues += it },
            scope = this,
        ) {
            pairing(
                calls = calls,
                associateBlock = {
                    started.complete(Unit)
                    suspendCancellableCoroutine { }
                },
            )
        }
        started.await()
        cancelOnboardingPairAttempt(
            attempt = attempt,
            pairing = true,
            connecting = false,
            cancelAssociate = { calls += "associate" },
            disconnectAdmitted = { calls += "disconnect" },
            clearPairing = { calls += "clear" },
            setPairing = { pairingValues += it },
            setConnecting = { calls += "busy:$it" },
            scope = this,
        )
        yield()
        assertNull(attempt.pairingJob)
        assertTrue(calls.contains("associate"))
        assertFalse(calls.contains("disconnect"))
        assertEquals(listOf(true, false), pairingValues.distinct())
    }

    @Test
    fun cancelWhileExternalConnectingDisconnects() = runBlocking {
        val calls = mutableListOf<String>()
        cancelOnboardingPairAttempt(
            attempt = OnboardingPairAttempt(),
            pairing = false,
            connecting = false,
            externalConnecting = true,
            cancelAssociate = { calls += "associate" },
            disconnectAdmitted = { calls += "disconnect" },
            clearPairing = { calls += "clear" },
            setPairing = { calls += "pairing:$it" },
            setConnecting = { calls += "busy:$it" },
            scope = this,
        )
        yield()
        assertEquals(listOf("associate", "disconnect", "pairing:false", "busy:false"), calls.toList())
    }

    @Test
    fun isOnboardingConnectionBusyReflectsConnectingAndSyncingStates() {
        assertFalse(isOnboardingConnectionBusy(RadioConnectionState.Disconnected.Idle))
        assertTrue(isOnboardingConnectionBusy(RadioConnectionState.Connecting(handle = "AA:BB:CC:DD:EE:FF")))
        assertTrue(isOnboardingConnectionBusy(RadioConnectionState.Syncing(handle = "AA:BB:CC:DD:EE:FF")))
        assertFalse(isOnboardingConnectionBusy(RadioConnectionState.Ready(handle = "AA:BB:CC:DD:EE:FF")))
    }

    @Test
    fun failedConnectClearsTheBusyFlag() = runBlocking {
        val calls = mutableListOf<String>()
        launchPairConnect(
            scope = this,
            connect = {
                calls += "connect"
                false
            },
            onSuccess = { calls += "ok" },
            setConnecting = { calls += "busy:$it" },
            attempt = 0,
            currentAttempt = { 0 },
        )
        yield()
        assertEquals(listOf("busy:true", "connect", "busy:false"), calls.toList())
    }

    @Test
    fun cancelledConnectClearsTheBusyFlagWhenTheAttemptIsStillCurrent() = runBlocking {
        val calls = mutableListOf<String>()
        val job = launchPairConnect(
            scope = this,
            connect = { suspendCancellableCoroutine { } },
            onSuccess = { calls += "ok" },
            setConnecting = { calls += "busy:$it" },
            attempt = 1,
            currentAttempt = { 1 },
        )
        yield()
        job.cancel()
        job.join()
        assertEquals(listOf("busy:true", "busy:false"), calls.toList())
    }

    @Test
    fun cancelLeavesAQuietScreenAlone() = runBlocking {
        val calls = mutableListOf<String>()
        val attempt = OnboardingPairAttempt()
        cancelOnboardingPairAttempt(
            attempt = attempt,
            connecting = false,
            cancelAssociate = { calls += "associate" },
            disconnectAdmitted = { calls += "disconnect" },
            clearPairing = { calls += "clear" },
            setConnecting = { calls += "busy:$it" },
            scope = this,
        )
        yield()
        assertTrue(calls.isEmpty())
        assertEquals(0, attempt.token)
    }

    @Test
    fun cancelDisconnectsAnAdmittedConnectAndClearsTheLatch() = runBlocking {
        val calls = mutableListOf<String>()
        val attempt = OnboardingPairAttempt()
        attempt.token = 1
        attempt.pairingLatched = true
        val started = CompletableDeferred<Unit>()
        val connectJob = launchPairConnect(
            scope = this,
            connect = {
                calls += "connect"
                started.complete(Unit)
                suspendCancellableCoroutine { }
            },
            onSuccess = { calls += "ok" },
            setConnecting = { calls += "inner:$it" },
            attempt = attempt.token,
            currentAttempt = { attempt.token },
        )
        attempt.job = connectJob
        started.await()
        cancelOnboardingPairAttempt(
            attempt = attempt,
            connecting = true,
            cancelAssociate = { calls += "associate" },
            disconnectAdmitted = { calls += "disconnect" },
            clearPairing = { calls += "clear" },
            setConnecting = { calls += "busy:$it" },
            scope = this,
        )
        connectJob.join()
        yield()
        assertNull(attempt.job)
        assertEquals(false, attempt.pairingLatched)
        assertTrue(calls.contains("disconnect"))
        assertTrue(calls.contains("clear"))
        assertTrue(calls.contains("busy:false"))
        assertTrue(calls.none { it == "ok" })
    }

    @Test
    fun cancelDuringTheChooserDoesNotDisconnect() = runBlocking {
        val calls = mutableListOf<String>()
        val attempt = OnboardingPairAttempt()
        attempt.pairingLatched = true
        cancelOnboardingPairAttempt(
            attempt = attempt,
            connecting = false,
            cancelAssociate = { calls += "associate" },
            disconnectAdmitted = { calls += "disconnect" },
            clearPairing = { calls += "clear" },
            setConnecting = { calls += "busy:$it" },
            scope = this,
        )
        yield()
        assertEquals(listOf("associate", "clear", "busy:false"), calls.toList())
        assertEquals(false, attempt.pairingLatched)
    }

    @Test
    fun forgetDropsEachLeftoverHandle() {
        val handles = mutableListOf<String>()
        forgetLeftoverCompanionAccessories(
            listOf(CompanionAssociation("aa", "Ada"), CompanionAssociation("bb", "Bea")),
        ) { handles += it }
        assertEquals(listOf("aa", "bb"), handles.toList())
    }

    @Test
    fun pickerAndScannedConnectWaitUntilIdle() {
        val calls = mutableListOf<String>()
        openOnboardingConnectPicker(
            show = false,
            consumePicker = { calls += "picker" },
            consumeCompanion = { calls += "companion" },
            begin = { calls += "begin" },
        )
        openOnboardingConnectPicker(
            show = true,
            consumePicker = { calls += "picker" },
            consumeCompanion = { calls += "companion" },
            begin = { calls += "begin" },
        )
        startScannedDeviceConnect(
            connecting = true,
            stopScan = { calls += "stop" },
            connect = { calls += "connect" },
        )
        startScannedDeviceConnect(
            connecting = false,
            stopScan = { calls += "stop" },
            connect = { calls += "connect" },
        )
        assertEquals(listOf("picker", "companion", "begin", "stop", "connect"), calls.toList())
    }

    private fun pairing(
        calls: MutableList<String>,
        associations: List<CompanionAssociation> = emptyList(),
        companionAvailable: Boolean = true,
        bluetoothGranted: Boolean = true,
        requestBluetoothResult: Boolean = true,
        associateResult: CompanionAssociateResult = CompanionAssociateResult.Cancelled,
        progressValues: MutableList<Boolean>? = null,
        scanRequests: MutableList<Boolean>? = null,
        associateBlock: (suspend () -> CompanionAssociateResult)? = null,
        onConnectOverride: ((String) -> Unit)? = null,
    ) = OnboardingCompanionPairing(
        associations = associations,
        savedDevices = emptyList(),
        connectionState = RadioConnectionState.Disconnected.Idle,
        lastConnectedId = null,
        isRadioLinked = false,
        companionAvailable = companionAvailable,
        bluetoothGranted = bluetoothGranted,
        disconnect = {},
        noteWantsConnection = {},
        setPendingSetup = { calls += "pending" },
        setPairingInProgress = { value ->
            progressValues?.add(value)
            calls += "progress"
        },
        requestBluetoothAndAwait = {
            calls += "bluetooth"
            requestBluetoothResult
        },
        showInAppScan = { requestPermission ->
            scanRequests?.add(requestPermission)
            calls += "scan"
        },
        associate = {
            if (associateBlock != null) {
                associateBlock()
            } else {
                calls += "associate"
                associateResult
            }
        },
        onConnect = { handle ->
            if (onConnectOverride != null) {
                onConnectOverride(handle)
            } else {
                calls += "connect:$handle"
            }
        },
        onCancelled = { calls += "cancelled" },
    )
}
