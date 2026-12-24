package one.meshcore.remotenode.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.core.resources.R
import one.meshcore.meshcore.NeighboursResponse
import one.meshcore.meshcore.StatusResponse
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.testNeighbour
import one.meshcore.remotenode.testNeighboursResponse
import one.meshcore.remotenode.testSession
import one.meshcore.remotenode.testStatusResponse
import one.meshcore.rust.CliWireReply
import one.meshcore.rust.NeighboursWireReply
import one.meshcore.rust.StatusWireReply
import one.meshcore.rust.TestMeshLink
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteStatusLifetimeTest {
    @Test
    fun hidingKeepsPendingNeighborPollButSendsNoMorePolls() = runTest {
        val reply = CompletableDeferred<NeighboursResponse>()
        val session = testSession(isConnected = true, permissionLevel = RoomPermissionLevel.ADMIN)
        val harness = RemoteAdminTestHarness.create(backgroundScope, sessions = listOf(session))
        try {
            val vm = NodeStatusViewModel(
                backgroundScope,
                session,
                NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { harness.currentRepeater },
                    nowEpochSeconds = { testScheduler.currentTime / 1_000.0 },
                ),
            )
            vm.setNeighborsExpanded(true)
            awaitRust { harness.link.requestNeighboursCalls.size == 1 && vm.state.value.neighborsLoaded }
            harness.link.onRequestNeighbours = { _, _, _, _ -> NeighboursWireReply.Deferred(reply) }
            val initial = harness.link.requestNeighboursCalls.size
            vm.startDiscovery()
            answerCli(harness.link, session.publicKey, "discover.neighbors", "OK")
            awaitRust { vm.discoveryDeadlineMillis != null }
            advanceTimeBy(5_000)
            awaitRust { harness.link.requestNeighboursCalls.size == initial + 1 }
            assertEquals(initial + 1, harness.link.requestNeighboursCalls.size)
            vm.setNeighborsExpanded(false)
            reply.complete(testNeighboursResponse(totalCount = 1, neighbours = listOf(testNeighbour())))
            awaitRust { vm.state.value.neighbors.size == 1 }
            assertEquals(1, vm.state.value.neighbors.size)
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(initial + 1, harness.link.requestNeighboursCalls.size)
            assertEquals(45, vm.state.value.discoverySecondsRemaining)
            vm.stopDiscovery()
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun discoveryExpiresFromAbsolutePostAckDeadlineOnForeground() = runTest {
        val session = testSession(isConnected = true, permissionLevel = RoomPermissionLevel.ADMIN)
        val harness = RemoteAdminTestHarness.create(backgroundScope, sessions = listOf(session))
        try {
            var now = 0.0
            val vm = NodeStatusViewModel(
                backgroundScope,
                session,
                NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { harness.currentRepeater },
                    nowEpochSeconds = { now },
                ),
            )
            runCurrent()
            vm.startDiscovery()
            awaitRust { harness.link.sendCommandCalls.lastOrNull()?.second?.endsWith("discover.neighbors") == true }
            now = 30.0
            answerCli(harness.link, session.publicKey, "discover.neighbors", "OK")
            awaitRust { vm.discoveryDeadlineMillis != null }
            vm.pauseDiscoveryPolls()
            now = 89.0
            vm.expireDiscoveryDeadline()
            assertTrue(vm.state.value.isDiscovering)
            now = 90.0
            vm.expireDiscoveryDeadline()
            assertFalse(vm.state.value.isDiscovering)
            assertEquals(0, vm.state.value.discoverySecondsRemaining)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun providerReplacementDiscardsPendingPollAndKeepsCountdown() = runTest {
        val reply = CompletableDeferred<NeighboursResponse>()
        val session = testSession(isConnected = true, permissionLevel = RoomPermissionLevel.ADMIN)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            sessions = listOf(session),
            linkConfigurator = {
                onRequestNeighbours = { _, _, _, _ -> NeighboursWireReply.Deferred(reply) }
            },
        )
        try {
            val vm = NodeStatusViewModel(
                backgroundScope,
                session,
                NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { harness.currentRepeater },
                    nowEpochSeconds = { testScheduler.currentTime / 1_000.0 },
                ),
            )
            runCurrent()
            vm.startDiscovery()
            answerCli(harness.link, session.publicKey, "discover.neighbors", "OK")
            awaitRust { vm.discoveryDeadlineMillis != null }
            advanceTimeBy(5_000)
            awaitRust { harness.link.requestNeighboursCalls.size == 1 }
            harness.currentRepeater = null
            reply.complete(testNeighboursResponse(totalCount = 1, neighbours = listOf(testNeighbour())))
            awaitRust { !harness.runtime.host.hasActiveOps }
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(vm.state.value.isDiscovering)
            assertEquals(50, vm.state.value.discoverySecondsRemaining)
            assertTrue(vm.state.value.neighbors.isEmpty())
            assertNull(vm.state.value.neighborsSectionError)
            vm.stopDiscovery()
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun repeaterRetryDoesNotReissueOnReplacedService() = runTest {
        val session = testSession(isConnected = true)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            sessions = listOf(session),
            linkConfigurator = {
                onRequestStatus = { _, _ -> StatusWireReply.Deferred(CompletableDeferred()) }
            },
        )
        try {
            val vm = harness.workspaces.family(session).repeaterStatus()
            vm.setStatusExpanded(true)
            awaitRust { harness.link.requestStatusCalls.size == 1 }
            assertEquals(1, harness.link.requestStatusCalls.size)
            harness.currentRepeater = null
            harness.runtime.bridgeProvider.awaitBridge().disconnectRequested()
            harness.advanceRustClock(500)
            awaitRust { !vm.state.value.isLoadingStatus }
            assertEquals(1, harness.link.requestStatusCalls.size)
            assertFalse(vm.state.value.isLoadingStatus)
            assertNull(vm.state.value.statusSectionError)
        } finally {
            harness.closeAsync()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class StoppedSessionReplacementTest {
    @Test
    fun stoppedSessionDoesNotPublishATimeoutAndTheReplacementReplyApplies() = runTest {
        val publicKey = filledKey(KEY_FILL)
        val session = testSession(
            publicKey = publicKey,
            isConnected = true,
            permissionLevel = RoomPermissionLevel.ADMIN,
        ).copy(name = NORTH_NAME)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            sessions = listOf(session),
            floodRouted = true,
            linkConfigurator = {
                onSendCommand = { _, _ -> CliWireReply.AckOnly(30_000u) }
                onRequestStatus = { _, _ -> StatusWireReply.Deferred(CompletableDeferred<StatusResponse>()) }
            },
        )
        var replacementHarness: RemoteAdminTestHarness? = null
        try {
            val family = harness.workspaces.family(session)
            val settings = family.repeaterSettings()
            val status = family.repeaterStatus()
            harness.workspaces.reattach()
            runCurrent()

            settings.loadBehavior()
            status.requestStatus()
            awaitRust { sentRepeat(harness.link, publicKey) && harness.link.requestStatusCalls.size == 1 }
            assertTrue(sentRepeat(harness.link, publicKey))
            val sentAtStop = harness.link.sendCommandCalls.size
            val statusAtStop = harness.link.requestStatusCalls.size
            assertEquals(1, statusAtStop)

            harness.closeAsync()
            awaitRust { !settings.state.value.behavior.load.isLoading && !status.state.value.isLoadingStatus }

            assertEquals(sentAtStop, harness.link.sendCommandCalls.size)
            assertEquals(statusAtStop, harness.link.requestStatusCalls.size)
            assertFalse(settings.state.value.behavior.load.hasError)
            assertFalse(settings.state.value.behavior.load.isLoading)
            assertFalse(settings.state.value.repeaterEnabled)
            assertNull(status.state.value.statusSectionError)
            assertFalse(status.state.value.isLoadingStatus)
            assertNull(status.state.value.status)

            val replacement = RemoteAdminTestHarness.create(
                scope = backgroundScope,
                sessions = listOf(session),
                floodRouted = true,
                linkConfigurator = {
                    statusResponse = testStatusResponse(publicKey = publicKey, battery = BATTERY, uptime = UPTIME)
                },
            ).also { replacementHarness = it }
            harness.currentRepeater = replacement.repeater
            harness.workspaces.reattach()
            runCurrent()

            status.requestStatus()
            awaitRust { status.state.value.status?.battery == BATTERY }
            assertEquals(BATTERY, status.state.value.status?.battery)
            assertEquals(UPTIME, status.state.value.status?.uptime)
            assertNull(status.state.value.statusSectionError)
        } finally {
            replacementHarness?.closeAsync()
            harness.closeAsync()
        }
    }
}

private fun filledKey(fill: Int): ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { fill.toByte() }

private fun sentRepeat(link: TestMeshLink, publicKey: ByteArray): Boolean =
    link.sendCommandCalls.any { (key, command) ->
        key.contentEquals(publicKey) && command.endsWith(REPEAT_QUERY)
    }

private const val NORTH_NAME = "North"
private const val KEY_FILL = 0xAB
private const val PUBLIC_KEY_LENGTH = 32
private const val PREFIX_LENGTH = 6
private const val REPEAT_QUERY = "get repeat"
private const val REPEAT_ON = "on"
private const val BATTERY = 80
private const val UPTIME = 10L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class SyncTimeApplyLockTest {
    @Test
    fun syncTimeStaysDisabledWhileBehaviorApplyIsInFlight() = runComposeUiTest {
        lateinit var syncTimeLabel: String
        val model = NodeSettingsViewModel(
            CoroutineScope(SupervisorJob()),
            Uuid.normalized(SESSION_ID),
            NodeSettingsViewModel.Dependencies { null },
        )
        setContent {
            syncTimeLabel = stringResource(R.string.remotenodes_remote_nodes_settings_sync_time)
            CompositionLocalProvider(LocalDensity provides Density(DENSITY_ONE)) {
                MaterialTheme {
                    NodeDeviceActionsSection(
                        isRadioReady = true,
                        state = BEHAVIOR_APPLYING,
                        viewModel = model,
                    )
                }
            }
        }
        val syncNodes = onAllNodesWithText(syncTimeLabel).fetchSemanticsNodes()
        val syncEnabled = syncNodes.any { node -> !node.config.contains(SemanticsProperties.Disabled) }
        assertTrue(
            syncNodes.isNotEmpty() && !syncEnabled,
            "sync time enabled=$syncEnabled applying=behavior hits=${syncNodes.size}",
        )
        model.cleanup()
    }
}

private val BEHAVIOR_APPLYING = NodeSettingsState(
    deviceActionsExpanded = true,
    activeMutations = setOf(RemoteMutation.BEHAVIOR),
)

private const val DENSITY_ONE = 1f
private const val SESSION_ID = "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA"
