package one.meshcore.remotenode.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.CLIOutputType
import one.meshcore.remotenode.NodeCliMessages
import one.meshcore.remotenode.TelemetryChartPoint
import one.meshcore.remotenode.testOwnerInfoResponse
import one.meshcore.remotenode.testSession
import one.meshcore.remotenode.testUuid
import one.meshcore.rust.CliWireReply
import one.meshcore.rust.TestMeshLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricChartLibraryTest {
    @Test
    fun callerValueBoundsAndSharedTimeBoundsRemainExact() {
        val domains = metricChartDomains(
            listOf(point(0.0, -140.0), point(120.0, -50.0)),
            listOf(point(180.0, -200.0)),
            -130.0..-60.0,
        )
        assertEquals(0.0..180.0, domains?.time)
        assertEquals(-130.0..-60.0, domains?.value)
        assertNull(metricChartDomains(emptyList(), emptyList(), null))
    }

    @Test
    fun coincidentLargeEpochAndFlatValuesHaveBoundedRenderDomains() {
        val epoch = 1_700_000_000.0
        val points = listOf(point(epoch, 4.1), point(epoch, 4.1))
        val domains = checkNotNull(metricChartDomains(points, emptyList(), null))
        assertEquals((epoch - 1.0)..(epoch + 1.0), domains.time)
        assertEquals(3.1, domains.value.start, absoluteTolerance = 1e-12)
        assertEquals(5.1, domains.value.endInclusive, absoluteTolerance = 1e-12)
    }

    @Test
    fun stationaryRawTimeSelectsNewCloserSamplesAndTheirCurrentValues() {
        val initial = listOf(point(0.0, 10.0), point(120.0, 30.0))
        assertEquals(0.0, metricChartScrubAt(60.0, initial, emptyList())?.snappedTimestamp)
        val appended = initial + point(61.0, 20.0)
        assertEquals(61.0, metricChartScrubAt(60.0, appended, emptyList())?.snappedTimestamp)
        val replaced = appended.map { if (it.timestampSeconds == 61.0) it.copy(value = 21.0) else it }
        assertEquals(21.0, metricChartScrubAt(60.0, replaced, emptyList())?.primary?.value)
    }

    @Test
    fun aUnionTimeThenSelectsTheNearestValueFromEachCurrentSeries() {
        val primary = listOf(point(0.0, 10.0), point(61.0, 20.0), point(120.0, 30.0))
        val secondary = listOf(point(50.0, 50.0), point(70.0, 70.0))
        val selection = checkNotNull(metricChartScrubAt(60.0, primary, secondary))
        assertEquals(61.0, selection.snappedTimestamp)
        assertEquals(20.0, selection.primary?.value)
        assertEquals(70.0, selection.secondary?.value)
    }

    @Test
    fun tiesKeepArrivalOrderAndPrimaryUnionPriority() {
        val primary = listOf(point(70.0, 1.0), point(50.0, 2.0), point(70.0, 3.0))
        val secondary = listOf(point(50.0, 4.0))
        val selection = checkNotNull(metricChartScrubAt(60.0, primary, secondary))
        assertEquals(70.0, selection.snappedTimestamp)
        assertEquals(1.0, selection.primary?.value)
        assertEquals(4.0, selection.secondary?.value)
        assertNull(metricChartScrubAt(60.0, emptyList(), emptyList()))
    }

    @Test
    fun anOldOrRepeatedReleaseCannotUnlockAnotherChart() {
        val state = ChartScrubScrollState()
        val old = Any()
        val current = Any()
        state.acquire(old)
        assertTrue(state.isScrubbing)
        state.acquire(current)
        state.release(old)
        state.release(old)
        assertTrue(state.isScrubbing)
        state.release(current)
        assertFalse(state.isScrubbing)
        state.release(current)
        assertFalse(state.isScrubbing)
    }

    @Test
    fun releasingTheNewestChartKeepsTheOlderHeldChartLocked() {
        val state = ChartScrubScrollState()
        val older = Any()
        val newer = Any()
        state.acquire(older)
        state.acquire(newer)
        state.release(newer)
        assertTrue(state.isScrubbing)
        state.release(older)
        assertFalse(state.isScrubbing)
    }

    private fun point(time: Double, value: Double) = TelemetryChartPoint(testUuid(1), time, value)
}

@OptIn(ExperimentalCoroutinesApi::class)
class MismatchedCliPrefixTest {
    @Test
    fun mismatchedPrefixDoesNotWriteTheOtherRepeater() = runTest {
        val northKey = filledKey(NORTH_FILL)
        val southKey = filledKey(SOUTH_FILL)
        val north = testSession(
            id = testUuid(NORTH_ID),
            publicKey = northKey,
            isConnected = true,
            permissionLevel = RoomPermissionLevel.ADMIN,
        ).copy(name = NORTH_NAME)
        val south = testSession(
            id = testUuid(SOUTH_ID),
            publicKey = southKey,
            isConnected = true,
            permissionLevel = RoomPermissionLevel.ADMIN,
        ).copy(name = SOUTH_NAME)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            sessions = listOf(north, south),
            floodRouted = true,
            linkConfigurator = {
                onSendCommand = { destKey, command ->
                    when {
                        command.endsWith(REPEAT_QUERY) -> CliWireReply.AckOnly(1_000u)
                        destKey.contentEquals(northKey) && command.endsWith("get advert.interval") ->
                            CliWireReply.Reply("${command.removeSuffix("get advert.interval")}120", northKey.copyOf(6))
                        destKey.contentEquals(northKey) && command.endsWith("get flood.advert.interval") ->
                            CliWireReply.Reply(
                                "${command.removeSuffix("get flood.advert.interval")}24",
                                northKey.copyOf(6),
                            )
                        destKey.contentEquals(northKey) && command.endsWith("get flood.max") ->
                            CliWireReply.Reply("${command.removeSuffix("get flood.max")}3", northKey.copyOf(6))
                        else -> CliWireReply.AckOnly(1_000u)
                    }
                }
            },
        )
        try {
            val northSettings = harness.workspaces.family(north).repeaterSettings()
            val southSettings = harness.workspaces.family(south).repeaterSettings()
            harness.workspaces.reattach()
            runCurrent()

            southSettings.loadBehavior()
            var expectedSouthCommands = 1
            repeat(4) {
                awaitRust {
                    harness.link.sendCommandCalls.count { it.first.contentEquals(southKey) } >= expectedSouthCommands
                }
                awaitCliResponseTimer(harness)
                harness.advanceRustClock(CLI_WAIT_MS)
                expectedSouthCommands++
            }
            awaitRust { !southSettings.state.value.behavior.load.isLoading }
            assertFalse(southSettings.state.value.repeaterEnabled)
            assertFalse(southSettings.state.value.behavior.load.isLoading)

            northSettings.loadBehavior()
            awaitRust { sentRepeat(harness.link, northKey) }
            assertTrue(sentRepeat(harness.link, northKey))

            harness.link.emitCliResponse(REPEAT_ON, northKey.copyOf(PREFIX_LENGTH))
            awaitRust {
                northSettings.state.value.repeaterEnabled && !northSettings.state.value.behavior.load.isLoading
            }

            assertTrue(northSettings.state.value.repeaterEnabled)
            assertFalse(northSettings.state.value.behavior.load.hasError)
            assertFalse(southSettings.state.value.repeaterEnabled)
        } finally {
            harness.closeAsync()
        }
    }
}

private fun filledKey(fill: Int): ByteArray = ByteArray(PUBLIC_KEY_LENGTH_SUITE_1) { fill.toByte() }

private fun sentRepeat(link: TestMeshLink, publicKey: ByteArray): Boolean =
    link.sendCommandCalls.any { (key, command) ->
        key.contentEquals(publicKey) && command.endsWith(REPEAT_QUERY)
    }

private const val NORTH_ID = 1
private const val SOUTH_ID = 2
private const val NORTH_FILL = 0x77
private const val SOUTH_FILL = 0x88
private const val NORTH_NAME = "North"
private const val SOUTH_NAME = "South"
private const val PUBLIC_KEY_LENGTH_SUITE_1 = 32
private const val PREFIX_LENGTH = 6
private const val REPEAT_QUERY = "get repeat"
private const val REPEAT_ON = "on"
private const val CLI_WAIT_MS = 15_000L

@OptIn(ExperimentalCoroutinesApi::class)
class NodeCliViewModelTest {
    private val messages = NodeCliMessages(
        bannerConnected = { name -> "Connected to $name" },
        bannerHint = "Type help",
        cancelled = "cancelled",
        rebootSent = "reboot sent",
        powerOffSent = "Power off command sent",
        promptSuffix = ">",
        help = listOf("help line"),
    )

    @Test
    fun refreshingLocalizedCopyKeepsStateAndUsesTheLatestMessages() = runTest {
        var currentMessages = messages
        val vm = NodeCliViewModel(
            scope = backgroundScope,
            sessionName = "r1",
            messages = { currentMessages },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = { null },
                sessionId = { null },
            ),
        )
        vm.setInput("draft")
        val originalLines = vm.state.value.outputLines

        currentMessages = messages.copy(promptSuffix = "#", help = listOf("localized help"))
        vm.refreshLocalizedCopy()

        assertEquals("draft", vm.state.value.currentInput)
        assertEquals(originalLines, vm.state.value.outputLines)
        assertEquals("@r1# ", vm.state.value.promptText)

        vm.setInput("help")
        vm.submit()
        runCurrent()
        assertEquals("localized help", vm.state.value.outputLines.last().text)
    }

    private fun TestScope.quietRepeaterCli(): QuietRepeaterCli {
        val reads = QuietRepeaterCliReads()
        val vm = NodeCliViewModel(
            scope = backgroundScope,
            sessionName = "r1",
            messages = { messages },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = {
                    reads.serviceReads += 1
                    null
                },
                sessionId = {
                    reads.sessionReads += 1
                    null
                },
            ),
        )
        return QuietRepeaterCli(vm, reads)
    }

    @Test
    fun localCliEditsAndEmptyControlsKeepRadioQuiet() = runTest {
        val quiet = quietRepeaterCli()
        val vm = quiet.vm
        vm.setInput("")
        vm.submit()
        vm.cancelCurrentCommand()
        vm.clearTabState()
        vm.historyUp()
        vm.setInput("status")
        runCurrent()

        assertEquals(0, quiet.reads.serviceReads)
        assertEquals(0, quiet.reads.sessionReads)
        assertEquals("status", vm.state.value.currentInput)
        assertFalse(vm.state.value.isWaitingForResponse)
    }

    @Test
    fun setInputPublishesCurrentInput() = runTest {
        val vm = NodeCliViewModel(
            scope = backgroundScope,
            sessionName = "r1",
            messages = { messages },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = { null },
                sessionId = { Uuid.normalized("A0000000-0000-0000-0000-000000000001") },
            ),
        )
        vm.setInput("status")
        assertEquals("status", vm.state.value.currentInput)
        assertTrue(vm.state.value.outputLines.isNotEmpty())
    }

    @Test
    fun clearEmptiesOutputBuffer() = runTest {
        val vm = NodeCliViewModel(
            scope = backgroundScope,
            sessionName = "r1",
            messages = { messages },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = { null },
                sessionId = { Uuid.normalized("A0000000-0000-0000-0000-000000000001") },
            ),
        )
        assertTrue(vm.state.value.outputLines.isNotEmpty())
        vm.clear()
        runCurrent()
        assertTrue(vm.state.value.outputLines.isEmpty())
        assertFalse(vm.state.value.isWaitingForResponse)
    }

    @Test
    fun submitWhileDisconnectedAppendsErrorLine() = runTest {
        val vm = NodeCliViewModel(
            scope = backgroundScope,
            sessionName = "r1",
            messages = { messages },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = { null },
                sessionId = { null },
            ),
        )
        vm.setInput("ver")
        vm.submit()
        runCurrent()

        val last = vm.state.value.outputLines.last()
        assertEquals(CLIOutputType.ERROR, last.type)
        assertFalse(vm.state.value.isWaitingForResponse)
    }

    @Test
    fun sendRawCommandOverrideRoutesToTheRoomSender() = runTest {
        val sent = mutableListOf<String>()
        val vm = NodeCliViewModel(
            scope = backgroundScope,
            sessionName = "room1",
            messages = { messages },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = { null },
                sessionId = { Uuid.normalized("A0000000-0000-0000-0000-000000000001") },
                sendRawCommand = { command, _ ->
                    sent += command
                    "guest.password: none"
                },
            ),
        )

        vm.setInput("get guest.password")
        vm.submit()
        runCurrent()

        assertEquals(listOf("get guest.password"), sent)
        assertTrue(vm.state.value.outputLines.any { it.text.contains("guest.password: none") })
    }

    @Test
    fun closeCancelsTheOwnedCommand() = runTest {
        var cancelled = false
        var sendCalls = 0
        val vm = NodeCliViewModel(
            scope = backgroundScope,
            sessionName = "room1",
            messages = { messages },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = { null },
                sessionId = { Uuid.normalized("A0000000-0000-0000-0000-000000000001") },
                sendRawCommand = { _, _ ->
                    sendCalls += 1
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                },
            ),
        )
        vm.setInput("status")
        vm.submit()
        runCurrent()
        assertTrue(vm.state.value.isWaitingForResponse)

        vm.close()
        runCurrent()

        assertTrue(cancelled)
        assertFalse(vm.state.value.isWaitingForResponse)
        assertEquals("cancelled", vm.state.value.outputLines.last().text)

        vm.setInput("again")
        vm.submit()
        vm.clear()
        runCurrent()

        assertEquals(1, sendCalls)
    }
}

private class QuietRepeaterCli(val vm: NodeCliViewModel, val reads: QuietRepeaterCliReads)

private class QuietRepeaterCliReads {
    var serviceReads = 0
    var sessionReads = 0
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeRegionLifetimeTest {
    @Test
    fun cancellationAfterRemoveAckPublishesTheAcceptedRemoval() = runTest {
        val remoteSession = testSession(isConnected = true, permissionLevel = RoomPermissionLevel.ADMIN)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            sessions = listOf(remoteSession),
            linkConfigurator = {
                ownerInfoResponse = testOwnerInfoResponse(firmwareVersion = "1.15.0")
            },
        )
        try {
            val vm = NodeSettingsViewModel(
                backgroundScope,
                remoteSession.id,
                NodeSettingsViewModel.Dependencies { harness.repeater },
            )
            runCurrent()

            vm.loadRegions()
            answerCli(harness.link, remoteSession.publicKey, "region", "* F\n pond F\n")
            answerCli(harness.link, remoteSession.publicKey, "region default", "default scope is pond")
            awaitRust { vm.state.value.regions.entries.any { it.name == "pond" } }
            assertTrue(vm.state.value.regions.entries.any { it.name == "pond" })

            vm.removeRegion("pond")
            answerCli(harness.link, remoteSession.publicKey, "region remove pond", "OK")
            awaitRust {
                harness.link.sendCommandCalls.lastOrNull()?.second?.endsWith("region default <null>") == true
            }
            harness.closeAsync()
            awaitRust { !vm.state.value.isMutating(RemoteMutation.REMOVE_REGION) }
            assertFalse(vm.state.value.regions.entries.any { it.name == "pond" })
            assertTrue(vm.state.value.regions.hasUnsavedChanges)
            assertNull(vm.state.value.applyBanner)
        } finally {
            harness.closeAsync()
        }
    }
}
