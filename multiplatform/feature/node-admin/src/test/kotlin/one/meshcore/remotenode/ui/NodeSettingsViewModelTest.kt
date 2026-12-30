package one.meshcore.remotenode.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.NodeSettingsValidation
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.RepeaterRegionEntry
import one.meshcore.remotenode.ownerInfoCharacterCount
import one.meshcore.remotenode.publicKeyPrefix
import one.meshcore.remotenode.testOwnerInfoResponse
import one.meshcore.remotenode.testSession
import one.meshcore.rust.OwnerInfoWireReply
import one.meshcore.rust.TestMeshLink
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSettingsViewModelTest {
    private lateinit var scope: CoroutineScope

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        closeTrackedSettingsHarnesses()
    }

    @Test
    fun loadMethodsAreSilentNoOpsWhenAdminServiceMissing() = runBlocking {
        val vm = disconnectedViewModel(scope)

        vm.loadDeviceInfo()
        vm.loadIdentity()
        vm.loadRadio()
        vm.loadContactInfo()
        vm.loadBehavior()
        vm.loadRegions()

        val state = vm.state.value
        assertFalse(state.deviceInfo.load.isLoading)
        assertFalse(state.identity.load.isLoading)
        assertFalse(state.radio.load.isLoading)
        assertFalse(state.contactInfo.load.isLoading)
        assertFalse(state.behavior.load.isLoading)
        assertFalse(state.regions.load.isLoading)
        assertEquals(null, state.applyBanner)
    }

    @Test
    fun loadOpenSectionsIsASilentNoOpWhenDisconnected() = runBlocking {
        val vm = disconnectedViewModel(scope)
        vm.loadOpenSections()
        val state = vm.state.value
        assertFalse(state.deviceInfo.load.isLoading)
        assertFalse(state.deviceInfo.load.loaded)
        assertFalse(state.radio.load.isLoading)
        assertFalse(state.radio.load.loaded)
        assertFalse(state.regions.load.isLoading)
        assertFalse(state.regions.load.loaded)
    }

    @Test
    fun everyActionReportsAMissingAdminService() = runBlocking {
        val actions = listOf<Pair<String, (NodeSettingsViewModel) -> Unit>>(
            "applyIdentity" to { it.applyIdentity() },
            "applyRadio" to { it.applyRadio() },
            "applyContactInfo" to { it.applyContactInfo() },
            "applyBehavior" to { it.applyBehavior() },
            "saveRegions" to { it.saveRegions() },
            "addRegion" to { it.addRegion() },
            "removeRegion" to { it.removeRegion("a") },
            "toggleRegionFlood" to { it.toggleRegionFlood("a") },
            "setDefaultScope" to { it.setDefaultScope("a") },
            "changePassword" to { it.changePassword() },
            "confirmReboot" to { it.confirmReboot() },
            "sendAdvert" to { it.sendAdvert() },
            "syncTime" to { it.syncTime() },
        )

        for ((name, action) in actions) {
            val vm = disconnectedViewModel(scope)
            action(vm)
            assertEquals(ApplyBanner.NoService, vm.state.value.applyBanner, "$name stayed silent")
        }
    }

    @Test
    fun aRefusedActionLeavesNothingSpinning() = runBlocking {
        val vm = disconnectedViewModel(scope)

        vm.applyRadio()
        vm.sendAdvert()
        vm.syncTime()

        val state = vm.state.value
        assertFalse(state.isMutating(RemoteMutation.ADVERT))
        assertFalse(state.isMutating(RemoteMutation.TIME_SYNC))
        assertFalse(state.isMutating(RemoteMutation.IDENTITY))
        assertFalse(state.isMutating(RemoteMutation.RADIO))
        assertFalse(state.isMutating(RemoteMutation.CONTACT_INFO))
        assertFalse(state.isMutating(RemoteMutation.BEHAVIOR))
        assertFalse(state.isMutating(RemoteMutation.SAVE_REGIONS))
    }

    @Test
    fun setLocationFromPickerFillsCoordinateFieldsWithoutFlaggingModifiedBeforeLoad() = runBlocking {
        val vm = disconnectedViewModel(scope)

        vm.setLocationFromPicker(latitude = 12.5, longitude = -34.25)

        val state = vm.state.value
        assertEquals("12.5", state.identity.latitudeText)
        assertEquals("-34.25", state.identity.longitudeText)
        assertFalse(state.identity.modified)
    }

    @Test
    fun expandingSectionSetsFlagWithoutLoadingWhenDisconnected() = runBlocking {
        val vm = NodeSettingsViewModel(
            scope = scope,
            sessionId = sessionId,
            dependencies = NodeSettingsViewModel.Dependencies(repeaterAdminService = { null }),
        )

        vm.setDeviceInfoExpanded(true)
        vm.setIdentityExpanded(true)
        vm.setRadioExpanded(true)
        vm.setContactInfoExpanded(true)
        vm.setBehaviorExpanded(true)
        vm.setRegionsExpanded(true)

        val state = vm.state.value
        assertTrue(state.deviceInfo.load.expanded)
        assertTrue(state.identity.load.expanded)
        assertTrue(state.radio.load.expanded)
        assertTrue(state.contactInfo.load.expanded)
        assertTrue(state.behavior.load.expanded)
        assertTrue(state.regions.load.expanded)
        assertFalse(state.deviceInfo.load.isLoading)
        assertFalse(state.deviceInfo.load.loaded)
        assertFalse(state.behavior.load.isLoading)
        assertFalse(state.behavior.load.loaded)
        assertFalse(state.regions.load.isLoading)
        assertFalse(state.regions.load.loaded)
    }

    @Test
    fun localDraftEditsAndCollapsedSectionsKeepRadioQuiet() = runTest {
        val quiet = quietRepeaterSettings()
        val vm = quiet.vm
        vm.setSecurityExpanded(true)
        vm.setDeviceActionsExpanded(true)
        vm.setShowRebootConfirm(false)
        vm.setDeviceInfoExpanded(false)
        vm.setIdentityExpanded(false)
        vm.setRadioExpanded(false)
        vm.setBehaviorExpanded(false)
        vm.setName("Ridge")
        vm.setLatitudeText("41.25")
        vm.setLongitudeText("-75.1")
        vm.setLocationFromPicker(latitude = 12.5, longitude = -34.25)
        vm.setOwnerInfo("shed")
        vm.setNewPassword("harbor9")
        vm.setConfirmPassword("harbor9")
        vm.setFrequencyText("910.0")
        vm.setBandwidth(62.5)
        vm.setSpreadingFactor(9)
        vm.setCodingRate(5)
        vm.setRepeaterEnabled(false)
        vm.setAdvertIntervalText("90")
        vm.setFloodAdvertIntervalText("6")
        vm.setFloodMaxHopsText("4")
        vm.setNewRegionName("pond")
        vm.setNewRegionParent(RepeaterRegionEntry.Parent.Named("duckburg"))
        runCurrent()

        quiet.assertStillQuiet()
        val state = vm.state.value
        assertEquals("Ridge", state.identity.name)
        assertEquals("12.5", state.identity.latitudeText)
        assertEquals("-34.25", state.identity.longitudeText)
        assertEquals("shed", state.contactInfo.ownerInfo)
        assertEquals("910.0", state.radio.frequencyText)
        assertEquals("62.5", state.radio.bandwidthText)
        assertEquals("9", state.radio.spreadingFactorText)
        assertEquals("5", state.radio.codingRateText)
        assertEquals("pond", state.regions.newRegionName)
        assertFalse(state.identity.modified)
        assertFalse(state.radio.modified)
        assertFalse(state.behavior.modified)
        assertFalse(state.contactInfo.modified)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSettingsAdvertClockTest {
    @AfterTest
    fun tearDown() = closeTrackedSettingsHarnesses()

    @Test
    fun sendAdvertRoutesThroughControllerAndBanners() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.sendAdvert()
        awaitCliCommand(h, "advert")
        assertTrue(vm.state.value.isMutating(RemoteMutation.ADVERT))
        assertTrue(h.nodeSession.sendCommandCalls.single().second.endsWith("advert"))

        emitAndDrainCli(h, "00|OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.ADVERT) }
        assertEquals(ApplyBanner.AdvertSent, vm.state.value.applyBanner)
        assertFalse(vm.state.value.isMutating(RemoteMutation.ADVERT))
    }

    @Test
    fun deniedAdvertSurfacesFirmwareError() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.sendAdvert()
        answerSettingsCli(h, "advert", "ERR: denied")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.ADVERT) }

        assertEquals(ApplyBanner.FirmwareError("denied"), vm.state.value.applyBanner)
        assertFalse(vm.state.value.isMutating(RemoteMutation.ADVERT))
    }

    @Test
    fun syncTimeRoutesThroughControllerAndBanners() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.syncTime()
        awaitCliCount(h, 1)
        assertTrue(vm.state.value.isMutating(RemoteMutation.TIME_SYNC))
        val sent = h.nodeSession.sendCommandCalls.single().second
        assertTrue(sent.contains("time "))
        assertFalse(sent.endsWith("clock sync"))

        emitAndDrainCli(h, "00|OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.TIME_SYNC) }
        assertEquals(ApplyBanner.TimeSynced, vm.state.value.applyBanner)
        assertFalse(vm.state.value.isMutating(RemoteMutation.TIME_SYNC))
    }

    @Test
    fun clockAheadDoesNotPublishSynced() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.syncTime()
        awaitCliCount(h, 1)
        assertTrue(vm.state.value.isMutating(RemoteMutation.TIME_SYNC))
        val sent = h.nodeSession.sendCommandCalls.single().second
        assertTrue(sent.contains("time "))

        emitAndDrainCli(h, "00|ERR: clock cannot go backwards")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.TIME_SYNC) }

        assertEquals(ApplyBanner.ClockAhead, vm.state.value.applyBanner)
        assertFalse(vm.state.value.isMutating(RemoteMutation.TIME_SYNC))
        assertEquals(null, vm.state.value.deviceInfo.deviceTimeUtc)
        assertEquals(null, vm.state.value.deviceInfo.deviceTimeEpochSeconds)
        assertEquals(null, vm.state.value.deviceInfo.clockDriftSeconds)
    }

    @Test
    fun clockErrorShowsTheFirmwareText() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.syncTime()
        awaitCliCount(h, 1)
        assertTrue(vm.state.value.isMutating(RemoteMutation.TIME_SYNC))
        val command = h.nodeSession.sendCommandCalls.last().second
        val marker = "time "
        assertTrue(command.contains(marker))
        assertFalse(command.contains("clock sync"))
        val epoch = command.substringAfterLast(marker)
        val prefix = command.removeSuffix(marker + epoch)
        emitAndDrainCli(h, "${prefix}ERR: denied")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.TIME_SYNC) }

        assertEquals(ApplyBanner.FirmwareError("denied"), vm.state.value.applyBanner)
        assertFalse(vm.state.value.isMutating(RemoteMutation.TIME_SYNC))
        assertEquals(null, vm.state.value.deviceInfo.deviceTimeUtc)
        assertEquals(null, vm.state.value.deviceInfo.deviceTimeEpochSeconds)
        assertEquals(null, vm.state.value.deviceInfo.clockDriftSeconds)
    }

    @Test
    fun aCancelledOwnerInfoReadPropagatesAndLeavesFirmwareUnset() = runTest {
        val parked = CompletableDeferred<OwnerInfoResponse>()
        val h = connectedHarness(backgroundScope) {
            onRequestOwnerInfo = { callIndex, _ ->
                if (callIndex == 1) {
                    OwnerInfoWireReply.Deferred(parked)
                } else {
                    OwnerInfoWireReply.Response(testOwnerInfoResponse(firmwareVersion = "v1.15.0"))
                }
            }
        }
        val vm = NodeSettingsViewModel(
            scope = backgroundScope,
            sessionId = h.session.id,
            dependencies = NodeSettingsViewModel.Dependencies { h.admin },
            nowEpochSeconds = { 0 },
        )

        var caughtCancellation = false
        val job = launch {
            try {
                vm.fetchNodeInfo()
            } catch (cancelled: CancellationException) {
                caughtCancellation = true
                throw cancelled
            }
        }
        awaitRust { h.nodeSession.requestOwnerInfoCalls.size == 1 }
        job.cancel()
        awaitRust { caughtCancellation && job.isCompleted }
        assertTrue(caughtCancellation)
        assertEquals(null, vm.state.value.deviceInfo.firmwareVersion)

        vm.fetchNodeInfo()
        assertEquals("v1.15.0", vm.state.value.deviceInfo.firmwareVersion)
    }

    @Test
    fun concurrentLoadOpenSectionsSharesOneOwnerInfoRequestWithoutDuplicateCliQueries() = runTest {
        val parked = CompletableDeferred<OwnerInfoResponse>()
        val h = connectedHarness(backgroundScope) {
            onRequestOwnerInfo = { callIndex, _ ->
                if (callIndex == 1) {
                    OwnerInfoWireReply.Deferred(parked)
                } else {
                    OwnerInfoWireReply.Response(
                        testOwnerInfoResponse(firmwareVersion = "v1.16.0", nodeName = "Ridge", ownerInfo = "Alice"),
                    )
                }
            }
        }
        val vm = NodeSettingsViewModel(
            scope = backgroundScope,
            sessionId = h.session.id,
            dependencies = NodeSettingsViewModel.Dependencies { h.admin },
            nowEpochSeconds = { 0 },
        )
        vm.setDeviceInfoExpanded(true)
        vm.setIdentityExpanded(true)
        vm.setContactInfoExpanded(true)
        awaitRust { h.nodeSession.requestOwnerInfoCalls.size == 1 }

        vm.loadOpenSections()
        runCurrent()
        assertEquals(1, h.nodeSession.requestOwnerInfoCalls.size)

        parked.complete(testOwnerInfoResponse(firmwareVersion = "v1.15.0", nodeName = "Ridge", ownerInfo = "Alice"))
        awaitRust {
            vm.state.value.deviceInfo.firmwareVersion == "v1.15.0" &&
                vm.state.value.identity.name == "Ridge" &&
                vm.state.value.contactInfo.ownerInfo == "Alice"
        }

        val cliCommands = h.nodeSession.sendCommandCalls.map { it.second }
        assertEquals(1, h.nodeSession.requestOwnerInfoCalls.size)
        assertFalse(cliCommands.any { it.endsWith("ver") })
        assertFalse(cliCommands.any { it.endsWith("get name") })
        assertFalse(cliCommands.any { it.endsWith("get owner.info") })

        vm.fetchNodeInfo()
        assertEquals(2, h.nodeSession.requestOwnerInfoCalls.size)
        assertEquals("v1.16.0", vm.state.value.deviceInfo.firmwareVersion)
    }

    @Test
    fun replaceSectionLoadRoutesUnexpectedExceptionToOnFailureWithoutCrashing() = runTest {
        val state = MutableStateFlow(SectionLoadState())
        val request = RemoteSectionRequest(backgroundScope)
        var captured: Exception? = null

        state.replaceSectionLoad(
            request = request,
            begin = { it.beginLoad() },
            cancelled = { it.copy(isLoading = false) },
            onFailure = { current, error ->
                captured = error
                current.finishLoad(loaded = false, hasError = true)
            },
        ) {
            error("boom")
        }
        request.job?.join()

        assertEquals("boom", captured?.message)
        assertFalse(state.value.isLoading)
        assertTrue(state.value.hasError)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSettingsRegionLoadTest {
    @AfterTest
    fun tearDown() = closeTrackedSettingsHarnesses()

    @Test
    fun defaultScopePublishesAfterTheRegionListLoads() = runTest {
        val h = connectedHarness(backgroundScope) {
            ownerInfoResponse = testOwnerInfoResponse(firmwareVersion = "v1.15.0")
        }
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        awaitCliCommand(h, "region")
        assertEquals("v1.15.0", vm.state.value.deviceInfo.firmwareVersion)
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        answerSettingsCli(h, "region default", "default scope is duckburg")
        awaitRust { vm.state.value.regions.defaultScopeLoaded }

        assertEquals("duckburg", vm.state.value.regions.defaultScopeName)
        assertTrue(vm.state.value.regions.defaultScopeLoaded)
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertFalse(vm.state.value.regions.load.hasError)
    }

    @Test
    fun chosenDefaultScopeSendsRegionDefault() = runTest {
        val h = connectedHarness(backgroundScope) {
            ownerInfoResponse = testOwnerInfoResponse(firmwareVersion = "v1.15.0")
        }
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n pond\n")
        answerSettingsCli(h, "region default", "default scope is duckburg")
        awaitRust { vm.state.value.regions.defaultScopeLoaded }

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setDefaultScope("pond")
        awaitCliCount(h, sentBefore + 1)
        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "region default pond", "default scope is now pond")
        awaitRust { vm.state.value.regions.defaultScopeName == "pond" }

        assertEquals("pond", vm.state.value.regions.defaultScopeName)
        assertTrue(vm.state.value.regions.defaultScopeLoaded)
        assertTrue(vm.state.value.regions.entries.first { it.name == "pond" }.floodAllowed)
        assertTrue(vm.state.value.regions.entries.first { it.name == "duckburg" }.floodAllowed)
        assertEquals(ApplyBanner.Success, vm.state.value.applyBanner)
    }

    @Test
    fun olderFirmwareLoadsRegionsWithoutAskingForDefaultScope() = runTest {
        val h = connectedHarness(backgroundScope) {
            ownerInfoResponse = testOwnerInfoResponse(firmwareVersion = "v1.14.1")
        }
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        awaitCliCommand(h, "region")
        assertEquals("v1.14.1", vm.state.value.deviceInfo.firmwareVersion)
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { !vm.state.value.regions.load.isLoading }

        assertTrue(h.nodeSession.sendCommandCalls.none { it.second.endsWith("region default") })
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertFalse(vm.state.value.regions.defaultScopeLoaded)
        assertEquals(null, vm.state.value.regions.defaultScopeName)
        assertFalse(vm.state.value.regions.load.hasError)
    }

    @Test
    fun clearedDefaultScopePublishesLoadedWithNoName() = runTest {
        val h = connectedHarness(backgroundScope) {
            ownerInfoResponse = testOwnerInfoResponse(firmwareVersion = "v1.15.0")
        }
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        answerSettingsCli(h, "region default", "default scope is <null>")
        awaitRust { vm.state.value.regions.defaultScopeLoaded }

        assertTrue(vm.state.value.regions.defaultScopeLoaded)
        assertEquals(null, vm.state.value.regions.defaultScopeName)
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertFalse(vm.state.value.regions.load.hasError)
    }

    @Test
    fun defaultScopeTimeoutStillPublishesTheRegionList() = runTest {
        val h = connectedHarness(backgroundScope) {
            ownerInfoResponse = testOwnerInfoResponse(firmwareVersion = "v1.15.0")
        }
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitCliCommand(h, "region default")
        assertTrue(h.nodeSession.sendCommandCalls.last().second.endsWith("region default"))
        timeoutSettingsCli(h, count = 1, startCount = 1)
        awaitRust { !vm.state.value.regions.isLoadingDefaultScope }

        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertFalse(vm.state.value.regions.defaultScopeLoaded)
        assertEquals(null, vm.state.value.regions.defaultScopeName)
        assertFalse(vm.state.value.regions.load.hasError)
    }

    @Test
    fun addedRegionPublishesFloodAllowed() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }
        assertTrue(vm.state.value.regions.load.loaded)

        vm.setNewRegionName("pond")
        vm.addRegion()
        answerSettingsCli(h, "region put pond", "OK")
        awaitRust { vm.state.value.regions.entries.any { it.name == "pond" } }

        val added = vm.state.value.regions.entries.first { it.name == "pond" }
        assertTrue(added.floodAllowed)
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertTrue(vm.state.value.regions.load.loaded)
        assertTrue(vm.state.value.regions.hasUnsavedChanges)
        assertEquals("", vm.state.value.regions.newRegionName)
    }

    @Test
    fun rejectedRegionAddKeepsTheTypedName() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }
        assertTrue(vm.state.value.regions.load.loaded)

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setNewRegionName("pond")
        vm.addRegion()
        awaitCliCount(h, sentBefore + 1)
        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "region put pond", "ERR: denied")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.RegionAddFailed }

        assertTrue(vm.state.value.regions.entries.none { it.name == "pond" })
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertEquals("pond", vm.state.value.regions.newRegionName)
        assertFalse(vm.state.value.regions.hasUnsavedChanges)
        assertEquals(ApplyBanner.RegionAddFailed, vm.state.value.applyBanner)
        assertTrue(vm.state.value.regions.load.loaded)
    }

    @Test
    fun invalidRegionNameDoesNotSendAndShowsAddFailed() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n")
        awaitRust { vm.state.value.regions.load.loaded }
        assertEquals(listOf("*"), vm.state.value.regions.entries.map { it.name })

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setNewRegionName("my region")
        vm.addRegion()
        runCurrent()

        assertEquals(sentBefore, h.nodeSession.sendCommandCalls.size)
        assertEquals(listOf("*"), vm.state.value.regions.entries.map { it.name })
        assertEquals("my region", vm.state.value.regions.newRegionName)
        assertFalse(vm.state.value.regions.hasUnsavedChanges)
        assertEquals(ApplyBanner.RegionAddValidationFailed, vm.state.value.applyBanner)
        assertTrue(vm.state.value.regions.load.loaded)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSettingsApplyCommandsTest {
    private lateinit var scope: CoroutineScope

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        closeTrackedSettingsHarnesses()
    }

    @Test
    fun editingFieldsWhileDisconnectedLeavesLocalStateConsistent() = runBlocking {
        val vm = NodeSettingsViewModel(
            scope = scope,
            sessionId = sessionId,
            dependencies = NodeSettingsViewModel.Dependencies(repeaterAdminService = { null }),
        )

        vm.setName("relay")
        vm.setLatitudeText("12.5")
        vm.setOwnerInfo("someone")
        vm.setNewPassword("pw")
        vm.setAdvertIntervalText("120")

        val state = vm.state.value
        assertEquals("relay", state.identity.name)
        assertEquals("12.5", state.identity.latitudeText)
        assertEquals("someone", state.contactInfo.ownerInfo)
        assertEquals("pw", state.security.newPassword)
        assertEquals("120", state.behavior.advertIntervalText)
    }

    @Test
    fun ownerInfoBeyondTheFirmwareCapIsFlagged() = runBlocking {
        val vm = NodeSettingsViewModel(
            scope = scope,
            sessionId = sessionId,
            dependencies = NodeSettingsViewModel.Dependencies(repeaterAdminService = { null }),
        )

        vm.setOwnerInfo("x".repeat(NodeSettingsValidation.OWNER_INFO_MAX_LENGTH))
        assertFalse(vm.state.value.contactInfo.ownerInfoTooLong)
        assertEquals(NodeSettingsValidation.OWNER_INFO_MAX_LENGTH, vm.state.value.contactInfo.ownerInfo.length)

        vm.setOwnerInfo("x".repeat(NodeSettingsValidation.OWNER_INFO_MAX_LENGTH + 1))
        assertTrue(vm.state.value.contactInfo.ownerInfoTooLong)
        assertEquals(NodeSettingsValidation.OWNER_INFO_MAX_LENGTH + 1, vm.state.value.contactInfo.ownerInfo.length)
    }

    @Test
    fun ownerInfoEnforces119Utf8ByteCapAndPipeNewlineConversion() = runBlocking {
        val vm = NodeSettingsViewModel(
            scope = scope,
            sessionId = sessionId,
            dependencies = NodeSettingsViewModel.Dependencies(repeaterAdminService = { null }),
        )
        val euro = "\u20AC"
        val fire = scalar(0x1F525)
        val acute = "e\u0301"

        vm.setOwnerInfo(euro.repeat(39))
        assertFalse(vm.state.value.contactInfo.ownerInfoTooLong)
        assertEquals(117, ownerInfoCharacterCount(vm.state.value.contactInfo.ownerInfo))

        vm.setOwnerInfo(euro.repeat(40))
        assertTrue(vm.state.value.contactInfo.ownerInfoTooLong)
        assertEquals(120, ownerInfoCharacterCount(vm.state.value.contactInfo.ownerInfo))

        vm.setOwnerInfo(fire.repeat(29))
        assertFalse(vm.state.value.contactInfo.ownerInfoTooLong)
        assertEquals(116, ownerInfoCharacterCount(vm.state.value.contactInfo.ownerInfo))

        vm.setOwnerInfo(fire.repeat(30))
        assertTrue(vm.state.value.contactInfo.ownerInfoTooLong)
        assertEquals(120, ownerInfoCharacterCount(vm.state.value.contactInfo.ownerInfo))

        vm.setOwnerInfo(acute.repeat(39))
        assertFalse(vm.state.value.contactInfo.ownerInfoTooLong)
        assertEquals(117, ownerInfoCharacterCount(vm.state.value.contactInfo.ownerInfo))

        vm.setOwnerInfo(acute.repeat(40))
        assertTrue(vm.state.value.contactInfo.ownerInfoTooLong)
        assertEquals(120, ownerInfoCharacterCount(vm.state.value.contactInfo.ownerInfo))

        val sent = mutableListOf<String>()
        val controller = one.meshcore.remotenode.NodeSettingsController(
            sendCommand = { cmd, _ ->
                sent += cmd
                if (cmd == "get owner.info") "> refreshed|line2" else "OK"
            },
            sendRawCommand = { cmd, _ ->
                sent += cmd
                "OK"
            },
            adminActions = one.meshcore.remotenode.NodeAdminActions(
                fetchClock = { one.meshcore.remotenode.RemoteClockReading("00:00 - 1/1/2026 UTC", 0L) },
                syncClock = { one.meshcore.remotenode.RemoteClockSyncOutcome.Synced(null) },
                forceAdvert = { one.meshcore.remotenode.RemoteAdvertOutcome.Sent },
                changeAdminPassword = {},
                reboot = {},
            ),
        )
        controller.setNodeInfo(null, null, "line1|line2")
        assertEquals("line1\nline2", controller.ownerInfo)
        assertEquals("line1\nline2", controller.originalOwnerInfo)

        controller.fetchContactInfo()
        assertEquals(listOf("get owner.info"), sent)
        assertEquals("refreshed\nline2", controller.ownerInfo)

        controller.ownerInfo = euro.repeat(40)
        assertEquals(
            one.meshcore.remotenode.SettingsApplyResult.InvalidFields,
            controller.applyContactInfoSettings(),
        )
        assertEquals(listOf("get owner.info"), sent)

        controller.ownerInfo = "a|b"
        assertEquals(
            one.meshcore.remotenode.SettingsApplyResult.Applied,
            controller.applyContactInfoSettings(),
        )
        assertEquals("set owner.info a|b", sent.last())
        assertEquals("a\nb", controller.ownerInfo)
        assertEquals("a\nb", controller.originalOwnerInfo)
    }

    @Test
    fun loadBehaviorPopulatesIsHiddenFromDiscover() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadBehavior()
        awaitCliCommand(h, "get repeat")
        emitAndDrainCli(h, "on")
        awaitCliCommand(h, "get advert.interval")
        emitAndDrainCli(h, "0")
        awaitCliCommand(h, "get flood.advert.interval")
        emitAndDrainCli(h, "0")
        awaitCliCommand(h, "get flood.max")
        emitAndDrainCli(h, "8")
        awaitRust { !vm.state.value.behavior.load.isLoading }

        assertTrue(vm.state.value.isHiddenFromDiscover)
    }

    private fun scalar(codePoint: Int): String {
        val value = codePoint - 0x10000
        val high = ((value shr 10) + 0xD800).toChar()
        val low = ((value and 0x3FF) + 0xDC00).toChar()
        return "$high$low"
    }

    @Test
    fun changedPasswordClearsBothFields() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.setNewPassword("harbor9")
        vm.setConfirmPassword("harbor9")
        vm.changePassword()
        answerSettingsCli(h, "password harbor9", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.PASSWORD) }

        assertEquals("", vm.state.value.security.newPassword)
        assertEquals("", vm.state.value.security.confirmPassword)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.PASSWORD))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun rejectedPasswordKeepsBothFields() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setNewPassword("harbor9")
        vm.setConfirmPassword("harbor9")
        vm.changePassword()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "password harbor9", "ERR: denied")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.PASSWORD) }

        assertEquals("harbor9", vm.state.value.security.newPassword)
        assertEquals("harbor9", vm.state.value.security.confirmPassword)
        assertFalse(vm.state.value.isFlashing(RemoteMutation.PASSWORD))
        assertEquals(ApplyBanner.PasswordFailed, vm.state.value.applyBanner)
    }

    @Test
    fun appliedAdvertIntervalSendsTheSetCommand() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.setAdvertIntervalText("120")
        vm.applyBehavior()
        answerSettingsCli(h, "set advert.interval 120", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.BEHAVIOR) }

        assertEquals("120", vm.state.value.behavior.advertIntervalText)
        assertFalse(vm.state.value.behavior.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.BEHAVIOR))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun appliedFloodAdvertIntervalSendsTheSetCommand() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setFloodAdvertIntervalText("6")
        vm.applyBehavior()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set flood.advert.interval 6", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.BEHAVIOR) }

        assertEquals("6", vm.state.value.behavior.floodAdvertIntervalText)
        assertEquals("", vm.state.value.behavior.advertIntervalText)
        assertEquals("", vm.state.value.behavior.floodMaxHopsText)
        assertFalse(vm.state.value.behavior.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.BEHAVIOR))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun appliedFloodMaxSendsTheSetCommand() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setFloodMaxHopsText("8")
        vm.applyBehavior()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set flood.max 8", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.BEHAVIOR) }

        assertEquals("8", vm.state.value.behavior.floodMaxHopsText)
        assertEquals("", vm.state.value.behavior.advertIntervalText)
        assertEquals("", vm.state.value.behavior.floodAdvertIntervalText)
        assertFalse(vm.state.value.behavior.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.BEHAVIOR))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun applyRadioPublishesTheChosenParameters() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setFrequencyText("869.5")
        vm.setBandwidth(125.0)
        vm.setSpreadingFactor(9)
        vm.setCodingRate(5)
        vm.applyRadio()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set radio 869.5,125.0,9,5", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.RADIO) }

        assertEquals("869.5", vm.state.value.radio.frequencyText)
        assertEquals("125", vm.state.value.radio.bandwidthText)
        assertEquals("9", vm.state.value.radio.spreadingFactorText)
        assertEquals("5", vm.state.value.radio.codingRateText)
        assertFalse(vm.state.value.radio.modified)
        assertEquals(ApplyBanner.RadioApplied, vm.state.value.applyBanner)
    }

    @Test
    fun revertingRadioFieldClearsModifiedFlag() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setFrequencyText("869.5")
        vm.setBandwidth(125.0)
        vm.setSpreadingFactor(9)
        vm.setCodingRate(5)
        vm.applyRadio()
        awaitCliCount(h, sentBefore + 1)
        answerSettingsCli(h, "set radio 869.5,125.0,9,5", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.RADIO) }
        assertFalse(vm.state.value.radio.modified)

        vm.setFrequencyText("915.0")
        assertTrue(vm.state.value.radio.modified)
        vm.setFrequencyText("869.5")
        assertFalse(vm.state.value.radio.modified)

        vm.setBandwidth(250.0)
        assertTrue(vm.state.value.radio.modified)
        vm.setBandwidth(125.0)
        assertFalse(vm.state.value.radio.modified)
    }

    @Test
    fun setLatitudePublishesTheDegreeValue() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        vm.setContactInfoExpanded(true)
        awaitRust { vm.state.value.identity.name == "Test Node" }

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setLatitudeText("40.7")
        vm.applyIdentity()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set lat 40.7", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.IDENTITY) }

        assertEquals("40.7", vm.state.value.identity.latitudeText)
        assertEquals("Test Node", vm.state.value.identity.name)
        assertEquals("", vm.state.value.identity.longitudeText)
        assertFalse(vm.state.value.identity.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.IDENTITY))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun setLongitudePublishesTheDegreeValue() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        vm.setContactInfoExpanded(true)
        awaitRust { vm.state.value.identity.name == "Test Node" }

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setLongitudeText("-75.1")
        vm.applyIdentity()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set lon -75.1", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.IDENTITY) }

        assertEquals("-75.1", vm.state.value.identity.longitudeText)
        assertEquals("Test Node", vm.state.value.identity.name)
        assertEquals("", vm.state.value.identity.latitudeText)
        assertFalse(vm.state.value.identity.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.IDENTITY))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun silentRebootStillShowsSent() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.setShowRebootConfirm(true)
        vm.confirmReboot()
        val command = awaitCliCommand(h, "reboot")
        assertTrue(command.endsWith("reboot"))
        assertFalse(vm.state.value.showRebootConfirm)
        assertTrue(vm.state.value.isMutating(RemoteMutation.REBOOT))

        awaitCliResponseTimer(h.remote)
        h.advanceRustClock(3_500)
        awaitRust { !vm.state.value.isMutating(RemoteMutation.REBOOT) }

        assertEquals(ApplyBanner.RebootSent, vm.state.value.applyBanner)
        assertFalse(vm.state.value.isMutating(RemoteMutation.REBOOT))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSettingsIdentityBehaviorTest {
    @AfterTest
    fun tearDown() = closeTrackedSettingsHarnesses()

    @Test
    fun savedRegionsClearsTheUnsavedFlag() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        vm.setNewRegionName("pond")
        vm.addRegion()
        answerSettingsCli(h, "region put pond", "OK")
        awaitRust { vm.state.value.regions.hasUnsavedChanges }
        assertTrue(vm.state.value.regions.hasUnsavedChanges)

        vm.saveRegions()
        answerSettingsCli(h, "region save", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.SAVE_REGIONS) }

        assertFalse(vm.state.value.regions.hasUnsavedChanges)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.SAVE_REGIONS))
        assertEquals(null, vm.state.value.applyBanner)
        assertTrue(vm.state.value.regions.entries.any { it.name == "pond" })
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
    }

    @Test
    fun rejectedRegionSaveKeepsTheUnsavedFlag() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        vm.setNewRegionName("pond")
        vm.addRegion()
        answerSettingsCli(h, "region put pond", "OK")
        awaitRust { vm.state.value.regions.hasUnsavedChanges }
        assertTrue(vm.state.value.regions.hasUnsavedChanges)
        assertEquals("", vm.state.value.regions.newRegionName)

        vm.saveRegions()
        answerSettingsCli(h, "region save", "ERR: denied")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.SAVE_REGIONS) }

        assertTrue(vm.state.value.regions.hasUnsavedChanges)
        assertFalse(vm.state.value.isFlashing(RemoteMutation.SAVE_REGIONS))
        assertFalse(vm.state.value.isMutating(RemoteMutation.SAVE_REGIONS))
        assertEquals(ApplyBanner.RegionsSaveFailed, vm.state.value.applyBanner)
        assertTrue(vm.state.value.regions.entries.any { it.name == "pond" })
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
    }

    @Test
    fun enabledRepeaterSendsSetRepeatOn() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.setRepeaterEnabled(true)
        vm.applyBehavior()
        answerSettingsCli(h, "set repeat on", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.BEHAVIOR) }

        assertTrue(vm.state.value.repeaterEnabled)
        assertFalse(vm.state.value.behavior.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.BEHAVIOR))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun disabledRepeaterSendsSetRepeatOff() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadBehavior()
        awaitCliCommand(h, "get repeat")
        emitAndDrainCli(h, "on")
        awaitCliCommand(h, "get advert.interval")
        emitAndDrainCli(h, "90")
        awaitCliCommand(h, "get flood.advert.interval")
        emitAndDrainCli(h, "12")
        awaitCliCommand(h, "get flood.max")
        emitAndDrainCli(h, "8")
        awaitRust { !vm.state.value.behavior.load.isLoading }

        assertTrue(vm.state.value.repeaterEnabled)
        assertEquals("90", vm.state.value.behavior.advertIntervalText)
        assertEquals("12", vm.state.value.behavior.floodAdvertIntervalText)
        assertEquals("8", vm.state.value.behavior.floodMaxHopsText)
        assertFalse(vm.state.value.behavior.modified)

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setRepeaterEnabled(false)
        vm.applyBehavior()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set repeat off", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.BEHAVIOR) }

        assertFalse(vm.state.value.repeaterEnabled)
        assertEquals("90", vm.state.value.behavior.advertIntervalText)
        assertEquals("12", vm.state.value.behavior.floodAdvertIntervalText)
        assertEquals("8", vm.state.value.behavior.floodMaxHopsText)
        assertFalse(vm.state.value.behavior.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.BEHAVIOR))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun rejectedRepeaterOffKeepsTheSwitchOff() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadBehavior()
        awaitCliCommand(h, "get repeat")
        emitAndDrainCli(h, "on")
        awaitCliCommand(h, "get advert.interval")
        emitAndDrainCli(h, "90")
        awaitCliCommand(h, "get flood.advert.interval")
        emitAndDrainCli(h, "12")
        awaitCliCommand(h, "get flood.max")
        emitAndDrainCli(h, "8")
        awaitRust { !vm.state.value.behavior.load.isLoading }

        assertTrue(vm.state.value.repeaterEnabled)
        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setRepeaterEnabled(false)
        assertTrue(vm.state.value.behavior.modified)
        vm.applyBehavior()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set repeat off", "ERR: denied")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.BEHAVIOR) }

        assertFalse(vm.state.value.repeaterEnabled)
        assertEquals("90", vm.state.value.behavior.advertIntervalText)
        assertEquals("12", vm.state.value.behavior.floodAdvertIntervalText)
        assertEquals("8", vm.state.value.behavior.floodMaxHopsText)
        assertTrue(vm.state.value.behavior.modified)
        assertFalse(vm.state.value.isFlashing(RemoteMutation.BEHAVIOR))
        assertFalse(vm.state.value.isMutating(RemoteMutation.BEHAVIOR))
        assertEquals(ApplyBanner.PartialFailure, vm.state.value.applyBanner)
    }

    @Test
    fun renamedRepeaterSendsSetName() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.setName("Ridge")
        vm.applyIdentity()
        answerSettingsCli(h, "set name Ridge", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.IDENTITY) }

        assertEquals("Ridge", vm.state.value.identity.name)
        assertFalse(vm.state.value.identity.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.IDENTITY))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun rejectedRenameKeepsTheTypedName() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        vm.setContactInfoExpanded(true)
        awaitRust { vm.state.value.identity.name == "Test Node" }

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setName("Ridge")
        assertTrue(vm.state.value.identity.modified)
        vm.applyIdentity()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set name Ridge", "ERR: denied")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.IDENTITY) }

        assertEquals("Ridge", vm.state.value.identity.name)
        assertEquals("", vm.state.value.identity.latitudeText)
        assertEquals("", vm.state.value.identity.longitudeText)
        assertTrue(vm.state.value.identity.modified)
        assertFalse(vm.state.value.isFlashing(RemoteMutation.IDENTITY))
        assertFalse(vm.state.value.isMutating(RemoteMutation.IDENTITY))
        assertEquals(ApplyBanner.PartialFailure, vm.state.value.applyBanner)
    }

    @Test
    fun dismissedFailureNoticeDoesNotSend() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        vm.setContactInfoExpanded(true)
        awaitRust { vm.state.value.identity.name == "Test Node" }

        vm.setName("Ridge")
        vm.applyIdentity()
        answerSettingsCli(h, "set name Ridge", "ERR: denied")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.PartialFailure }
        assertEquals(ApplyBanner.PartialFailure, vm.state.value.applyBanner)

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.clearApplyBanner()
        runCurrent()

        assertEquals(sentBefore, h.nodeSession.sendCommandCalls.size)
        assertEquals(null, vm.state.value.applyBanner)
        assertEquals("Ridge", vm.state.value.identity.name)
        assertEquals("", vm.state.value.identity.latitudeText)
        assertEquals("", vm.state.value.identity.longitudeText)
        assertTrue(vm.state.value.identity.modified)
        assertFalse(vm.state.value.isFlashing(RemoteMutation.IDENTITY))
        assertFalse(vm.state.value.isMutating(RemoteMutation.IDENTITY))
    }

    @Test
    fun changedOwnerInfoSendsSetOwnerInfo() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.setOwnerInfo("shed")
        vm.applyContactInfo()
        answerSettingsCli(h, "set owner.info shed", "OK")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.CONTACT_INFO) }

        assertEquals("shed", vm.state.value.contactInfo.ownerInfo)
        assertFalse(vm.state.value.contactInfo.modified)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.CONTACT_INFO))
        assertEquals(null, vm.state.value.applyBanner)
    }

    @Test
    fun rejectedOwnerInfoKeepsTheTypedText() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        vm.setContactInfoExpanded(true)
        awaitRust { vm.state.value.contactInfo.load.loaded }

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.setOwnerInfo("shed")
        vm.applyContactInfo()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "set owner.info shed", "ERR: denied")
        awaitRust { !vm.state.value.isMutating(RemoteMutation.CONTACT_INFO) }

        assertEquals("shed", vm.state.value.contactInfo.ownerInfo)
        assertTrue(vm.state.value.contactInfo.modified)
        assertFalse(vm.state.value.isFlashing(RemoteMutation.CONTACT_INFO))
        assertFalse(vm.state.value.isMutating(RemoteMutation.CONTACT_INFO))
        assertEquals(ApplyBanner.PartialFailure, vm.state.value.applyBanner)
    }

    @Test
    fun deniedFloodMarksUnsavedChanges() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        vm.toggleRegionFlood("duckburg")
        answerSettingsCli(h, "region denyf duckburg", "OK")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.Success }

        val duckburg = vm.state.value.regions.entries.first { it.name == "duckburg" }
        assertFalse(duckburg.floodAllowed)
        assertTrue(vm.state.value.regions.hasUnsavedChanges)
        assertTrue(vm.state.value.regions.load.loaded)
        assertEquals(ApplyBanner.Success, vm.state.value.applyBanner)
    }

    @Test
    fun allowedFloodMarksUnsavedChanges() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg\n")
        awaitRust { vm.state.value.regions.load.loaded }

        val before = vm.state.value.regions.entries.first { it.name == "duckburg" }
        assertFalse(before.floodAllowed)

        vm.toggleRegionFlood("duckburg")
        answerSettingsCli(h, "region allowf duckburg", "OK")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.Success }

        val duckburg = vm.state.value.regions.entries.first { it.name == "duckburg" }
        assertTrue(duckburg.floodAllowed)
        assertTrue(vm.state.value.regions.entries.first { it.name == "*" }.floodAllowed)
        assertTrue(vm.state.value.regions.hasUnsavedChanges)
        assertTrue(vm.state.value.regions.load.loaded)
        assertEquals(ApplyBanner.Success, vm.state.value.applyBanner)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSettingsRegionEditTest {
    @AfterTest
    fun tearDown() = closeTrackedSettingsHarnesses()

    @Test
    fun rejectedFloodAllowKeepsFloodOff() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg\n")
        awaitRust { vm.state.value.regions.load.loaded }

        val before = vm.state.value.regions.entries.first { it.name == "duckburg" }
        assertFalse(before.floodAllowed)

        vm.toggleRegionFlood("duckburg")
        answerSettingsCli(h, "region allowf duckburg", "ERR: denied")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.RegionUnknown }

        val duckburg = vm.state.value.regions.entries.first { it.name == "duckburg" }
        assertFalse(duckburg.floodAllowed)
        assertFalse(vm.state.value.regions.hasUnsavedChanges)
        assertTrue(vm.state.value.regions.load.loaded)
        assertEquals(ApplyBanner.RegionUnknown, vm.state.value.applyBanner)
    }

    @Test
    fun rejectedFloodDenyKeepsFloodOn() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        val before = vm.state.value.regions.entries.first { it.name == "duckburg" }
        assertTrue(before.floodAllowed)

        vm.toggleRegionFlood("duckburg")
        answerSettingsCli(h, "region denyf duckburg", "ERR: denied")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.RegionUnknown }

        val duckburg = vm.state.value.regions.entries.first { it.name == "duckburg" }
        assertTrue(duckburg.floodAllowed)
        assertFalse(vm.state.value.regions.hasUnsavedChanges)
        assertTrue(vm.state.value.regions.load.loaded)
        assertEquals(ApplyBanner.RegionUnknown, vm.state.value.applyBanner)
    }

    @Test
    fun removedRegionDropsThatRow() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        vm.removeRegion("duckburg")
        answerSettingsCli(h, "region remove duckburg", "OK")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.Success }

        assertFalse(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertTrue(vm.state.value.regions.entries.any { it.name == "*" })
        assertTrue(vm.state.value.regions.hasUnsavedChanges)
        assertTrue(vm.state.value.regions.load.loaded)
        assertEquals(ApplyBanner.Success, vm.state.value.applyBanner)
    }

    @Test
    fun firmwareNotEmptyKeepsTheRegion() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        vm.removeRegion("duckburg")
        answerSettingsCli(h, "region remove duckburg", "region not empty")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.RegionNotEmpty }

        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertTrue(vm.state.value.regions.entries.any { it.name == "*" })
        assertFalse(vm.state.value.regions.hasUnsavedChanges)
        assertEquals(null, vm.state.value.regions.blockedDeleteRegionName)
        assertTrue(vm.state.value.regions.load.loaded)
        assertEquals(ApplyBanner.RegionNotEmpty, vm.state.value.applyBanner)
    }

    @Test
    fun rejectedRegionRemoveKeepsTheRegion() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        vm.removeRegion("duckburg")
        answerSettingsCli(h, "region remove duckburg", "ERR: denied")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.RegionRemoveFailed }

        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertTrue(vm.state.value.regions.entries.any { it.name == "*" })
        assertFalse(vm.state.value.regions.hasUnsavedChanges)
        assertEquals(null, vm.state.value.regions.blockedDeleteRegionName)
        assertTrue(vm.state.value.regions.load.loaded)
        assertEquals(ApplyBanner.RegionRemoveFailed, vm.state.value.applyBanner)
    }

    @Test
    fun parentRegionDeleteStaysBlocked() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n  pond F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.removeRegion("duckburg")
        runCurrent()

        assertEquals(sentBefore, h.nodeSession.sendCommandCalls.size)
        assertEquals("duckburg", vm.state.value.regions.blockedDeleteRegionName)
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertTrue(vm.state.value.regions.entries.any { it.name == "pond" })
        assertFalse(vm.state.value.regions.hasUnsavedChanges)

        vm.dismissBlockedDelete()
        runCurrent()
        assertEquals(null, vm.state.value.regions.blockedDeleteRegionName)
        assertEquals(sentBefore, h.nodeSession.sendCommandCalls.size)
    }

    @Test
    fun addedChildRegionSendsPutWithThatParent() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRegions()
        answerSettingsCli(h, "region", "* F\n duckburg F\n")
        awaitRust { vm.state.value.regions.load.loaded }

        val duckburg = vm.state.value.regions.entries.first { it.name == "duckburg" }
        val wildcard = vm.state.value.regions.entries.first { it.name == "*" }
        vm.setNewRegionParent(RepeaterRegionEntry.Parent.Named("duckburg"))
        vm.beginAddChild(wildcard)
        assertEquals(RepeaterRegionEntry.Parent.Unscoped, vm.state.value.regions.newRegionParent)

        vm.beginAddChild(duckburg)
        assertEquals(RepeaterRegionEntry.Parent.Named("duckburg"), vm.state.value.regions.newRegionParent)
        vm.setNewRegionName("pond")
        val sentBefore = h.nodeSession.sendCommandCalls.size
        vm.addRegion()
        awaitCliCount(h, sentBefore + 1)

        assertEquals(sentBefore + 1, h.nodeSession.sendCommandCalls.size)
        answerSettingsCli(h, "region put pond duckburg", "OK")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.Success }

        val added = vm.state.value.regions.entries.first { it.name == "pond" }
        assertEquals("duckburg", added.parentName)
        assertEquals(2, added.depth)
        assertTrue(added.floodAllowed)
        assertTrue(vm.state.value.regions.entries.any { it.name == "duckburg" })
        assertEquals("", vm.state.value.regions.newRegionName)
        assertEquals(RepeaterRegionEntry.Parent.Unscoped, vm.state.value.regions.newRegionParent)
        assertTrue(vm.state.value.regions.hasUnsavedChanges)
        assertEquals(ApplyBanner.Success, vm.state.value.applyBanner)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSettingsRangeBannerTest {
    @AfterTest
    fun tearDown() = closeTrackedSettingsHarnesses()

    @Test
    fun applyRadioBannersTheRestartRequirement() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRadio()
        awaitCliCommand(h, "get radio")
        emitAndDrainCli(h, "915.0,250.0,10,5")
        awaitRust { vm.state.value.radio.load.loaded }
        vm.setSpreadingFactor(11)
        vm.applyRadio()
        awaitCliCommand(h, "set radio 915.0,250.0,11,5")
        emitAndDrainCli(h, "OK")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.RadioApplied }

        assertEquals(ApplyBanner.RadioApplied, vm.state.value.applyBanner)
    }

    @Test
    fun rejectedRadioApplyDoesNotShowTheRestartNotice() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadRadio()
        answerSettingsCli(h, "get radio", "915.0,250.0,10,5")
        awaitRust { vm.state.value.radio.load.loaded }

        vm.setSpreadingFactor(11)
        vm.applyRadio()
        answerSettingsCli(h, "set radio 915.0,250.0,11,5", "ERR: denied")
        awaitRust { vm.state.value.applyBanner == ApplyBanner.RadioApplyFailed }

        assertEquals("915.0", vm.state.value.radio.frequencyText)
        assertEquals("11", vm.state.value.radio.spreadingFactorText)
        assertEquals("5", vm.state.value.radio.codingRateText)
        assertTrue(vm.state.value.radio.modified)
        assertFalse(vm.state.value.isMutating(RemoteMutation.RADIO))
        assertEquals(ApplyBanner.RadioApplyFailed, vm.state.value.applyBanner)
    }

    @Test
    fun deviceInfoPublishesTheClockAsEpochSeconds() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()

        vm.loadDeviceInfo()
        awaitCliCommand(h, "clock")
        emitAndDrainCli(h, DEVICE_CLOCK_REPLY)
        awaitRust { vm.state.value.deviceInfo.deviceTimeEpochSeconds != null }

        assertEquals(DEVICE_CLOCK_EPOCH_SECONDS, vm.state.value.deviceInfo.deviceTimeEpochSeconds)
    }

    @Test
    fun deviceInfoPublishesClockDriftFromTheNodeClock() = runTest {
        val h = connectedHarness(backgroundScope)
        val now = DEVICE_CLOCK_EPOCH_SECONDS - 400
        val vm = NodeSettingsViewModel(
            backgroundScope,
            h.session.id,
            NodeSettingsViewModel.Dependencies { h.admin },
            nowEpochSeconds = { now },
        )
        runCurrent()
        vm.loadDeviceInfo()
        awaitCliCommand(h, "clock")
        emitAndDrainCli(h, DEVICE_CLOCK_REPLY)
        awaitRust { vm.state.value.deviceInfo.clockDriftSeconds != null }
        assertEquals(400.0, vm.state.value.deviceInfo.clockDriftSeconds)
    }

    @Test
    fun binaryOwnerInfoPreFetchFillsNameAndContactInfo() = runTest {
        val h = connectedHarness(backgroundScope) {
            ownerInfoResponse = testOwnerInfoResponse(
                firmwareVersion = "v1.12.0",
                nodeName = "Ridge Relay",
                ownerInfo = "ops@example",
            )
        }
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        vm.setContactInfoExpanded(true)
        awaitRust { vm.state.value.contactInfo.ownerInfo == "ops@example" }

        assertEquals(1, h.nodeSession.requestOwnerInfoCalls.size)
        assertEquals("v1.12.0", vm.state.value.deviceInfo.firmwareVersion)
        assertEquals("Ridge Relay", vm.state.value.identity.name)
        assertEquals("ops@example", vm.state.value.contactInfo.ownerInfo)
    }

    @Test
    fun cleanupRejectsLaterDeviceActions() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(backgroundScope, h.session.id, NodeSettingsViewModel.Dependencies { h.admin })
        runCurrent()
        val trafficBeforeCleanup = h.nodeSession.radioTraffic()

        vm.cleanup()
        vm.sendAdvert()
        vm.syncTime()
        vm.confirmReboot()
        runCurrent()

        assertEquals(trafficBeforeCleanup, h.nodeSession.radioTraffic())
    }

    @Test
    fun reAuthenticatingAfterRebootResetsEndedNodeSettingsViewModel() = runTest {
        val h = connectedHarness(backgroundScope)
        val family = h.remote.workspaces.family(h.session)
        val first = family.repeaterSettings()
        runCurrent()

        first.confirmReboot()
        awaitCliCommand(h, "reboot")
        awaitCliResponseTimer(h.remote)
        h.advanceRustClock(3_500)
        awaitRust { first.state.value.sessionEnded }

        family.adoptTarget(h.session.copy(isConnected = true))
        val sameVm = family.repeaterSettings()
        assertSame(first, sameVm)
        assertTrue(sameVm.state.value.sessionEnded)
        assertEquals(ApplyBanner.RebootSent, sameVm.state.value.applyBanner)

        family.adoptTarget(h.session.copy(isConnected = false))
        family.adoptTarget(h.session.copy(isConnected = true))
        val reauthenticated = family.repeaterSettings()
        assertNotSame(first, reauthenticated)
        assertFalse(reauthenticated.state.value.sessionEnded)

        family.adoptTarget(
            h.session.copy(
                isConnected = true,
                lastConnectedDate = (h.session.lastConnectedDate ?: 0.0) + 1.0,
            ),
        )
        val freshLogin = family.repeaterSettings()
        assertNotSame(reauthenticated, freshLogin)
        assertFalse(freshLogin.state.value.sessionEnded)
    }

    @Test
    fun sameSessionReconnectClearsDirtyNodeSettingsDrafts() = runTest {
        val h = connectedHarness(backgroundScope)
        val family = h.remote.workspaces.family(h.session)
        val first = family.repeaterSettings()
        first.setName("Unsaved Draft")
        assertEquals("Unsaved Draft", first.state.value.identity.name)

        family.adoptTarget(h.session.copy(isConnected = false))
        family.adoptTarget(h.session.copy(isConnected = true))

        val replaced = family.repeaterSettings()
        assertNotSame(first, replaced)
        assertEquals("", replaced.state.value.identity.name)
    }

    @Test
    fun rebootDisconnectsRepeaterSessionAndBlocksSubsequentMutations() = runTest {
        val h = connectedHarness(backgroundScope)
        val vm = NodeSettingsViewModel(
            backgroundScope,
            h.session.id,
            NodeSettingsViewModel.Dependencies(
                sessionPublicKey = { h.session.publicKey },
                repeaterAdminService = { h.admin },
            ),
        )
        runCurrent()

        vm.confirmReboot()
        awaitCliCommand(h, "reboot")
        awaitCliResponseTimer(h.remote)
        h.advanceRustClock(3_500)
        awaitRust { !vm.state.value.isMutating(RemoteMutation.REBOOT) }

        assertTrue(vm.state.value.sessionEnded)
        assertEquals(ApplyBanner.RebootSent, vm.state.value.applyBanner)
        assertNull(h.admin.getConnectedSession(h.session.radioID, h.session.publicKeyPrefix))

        val trafficAfterReboot = h.nodeSession.radioTraffic()
        vm.applyIdentity()
        vm.applyRadio()
        vm.applyContactInfo()
        vm.applyBehavior()
        vm.sendAdvert()
        vm.syncTime()
        vm.confirmReboot()
        vm.loadDeviceInfo()
        runCurrent()

        assertEquals(trafficAfterReboot, h.nodeSession.radioTraffic())
        assertEquals(ApplyBanner.RebootSent, vm.state.value.applyBanner)
    }

    @Test
    fun cancellingOneOwnerInfoCallerDoesNotAbortConcurrentWaiter() = runTest {
        val parked = CompletableDeferred<OwnerInfoResponse>()
        val h = connectedHarness(backgroundScope) {
            onRequestOwnerInfo = { _, _ -> OwnerInfoWireReply.Deferred(parked) }
        }
        val vm = NodeSettingsViewModel(
            scope = backgroundScope,
            sessionId = h.session.id,
            dependencies = NodeSettingsViewModel.Dependencies { h.admin },
            nowEpochSeconds = { 0 },
        )

        val callerA = launch { vm.fetchNodeInfo() }
        awaitRust { h.nodeSession.requestOwnerInfoCalls.size == 1 }
        val callerB = launch { vm.fetchNodeInfo() }
        runCurrent()

        callerA.cancel()
        awaitRust { callerA.isCompleted }
        assertFalse(callerB.isCompleted)

        parked.complete(
            testOwnerInfoResponse(firmwareVersion = "v1.18.0", nodeName = "Summit", ownerInfo = "team@mesh"),
        )
        awaitRust { callerB.isCompleted }

        assertEquals(1, h.nodeSession.requestOwnerInfoCalls.size)
        assertEquals("v1.18.0", vm.state.value.deviceInfo.firmwareVersion)
        assertEquals("Summit", vm.state.value.identity.name)
        assertEquals("team@mesh", vm.state.value.contactInfo.ownerInfo)
    }
}

private val sessionId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")

private const val RUST_CLI_TIMEOUT_MS = 15_000L
private const val RADIO_ERR_UNSUPPORTED = 1

private const val DEVICE_CLOCK_REPLY = "12:00 - 1/1/2026 UTC"
private const val DEVICE_CLOCK_EPOCH_SECONDS = 1_767_268_800L

private val trackedSettingsHarnesses = CopyOnWriteArrayList<RemoteAdminTestHarness>()

private fun closeTrackedSettingsHarnesses() {
    val snapshot = trackedSettingsHarnesses.toList()
    trackedSettingsHarnesses.clear()
    snapshot.forEach { it.close() }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.awaitCliCount(h: Harness, expected: Int) {
    awaitRust { h.nodeSession.sendCommandCalls.size >= expected }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.awaitCliCommand(h: Harness, suffix: String): String {
    awaitRust { h.nodeSession.sendCommandCalls.lastOrNull()?.second?.endsWith(suffix) == true }
    return h.nodeSession.sendCommandCalls.last().second
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.emitAndDrainCli(h: Harness, text: String) {
    val beforeMessages = h.nodeSession.getMessageCalls.size
    val beforeCommands = h.nodeSession.sendCommandCalls.size
    val beforeInbound = h.remote.inboundCliCount.get()
    val hadActiveOp = h.remote.runtime.host.hasActiveOps
    h.nodeSession.emitCliResponse(text, h.session.publicKey.copyOf(6))
    awaitRust {
        h.nodeSession.getMessageCalls.size >= beforeMessages + 2 &&
            (
                h.remote.inboundCliCount.get() > beforeInbound ||
                    h.nodeSession.sendCommandCalls.size > beforeCommands ||
                    (hadActiveOp && !h.remote.runtime.host.hasActiveOps)
                )
    }
    runCurrent()
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.answerSettingsCli(h: Harness, suffix: String, body: String) {
    val command = awaitCliCommand(h, suffix)
    assertTrue(command.endsWith(suffix))
    val wirePrefix = command.removeSuffix(suffix)
    emitAndDrainCli(h, "$wirePrefix$body")
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.timeoutSettingsCli(h: Harness, count: Int = 1, startCount: Int = 0) {
    for (i in 1..count) {
        val target = startCount + i
        awaitRust {
            h.nodeSession.sendCommandCalls.size >= target &&
                h.remote.scheduler.waitingCount.get() > 0 &&
                h.remote.runtime.host.hasActiveOps
        }
        h.advanceRustClock(RUST_CLI_TIMEOUT_MS)
        awaitRust { !h.remote.runtime.host.hasActiveOps }
        runCurrent()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.quietRepeaterSettings(): QuietRepeaterSettings {
    var adminReads = 0
    val vm = NodeSettingsViewModel(
        backgroundScope,
        sessionId,
        NodeSettingsViewModel.Dependencies {
            adminReads += 1
            null
        },
    )
    runCurrent()
    val adminAfterInit = adminReads
    assertEquals(0, adminAfterInit)
    return QuietRepeaterSettings(vm, adminAfterInit) { adminReads }
}

private class QuietRepeaterSettings(
    val vm: NodeSettingsViewModel,
    private val adminAfterInit: Int,
    private val adminReads: () -> Int,
) {
    fun assertStillQuiet() {
        assertEquals(adminAfterInit, adminReads())
    }
}

private fun disconnectedViewModel(scope: CoroutineScope) = NodeSettingsViewModel(
    scope = scope,
    sessionId = sessionId,
    dependencies = NodeSettingsViewModel.Dependencies(repeaterAdminService = { null }),
)

private suspend fun connectedHarness(
    serviceScope: CoroutineScope,
    linkConfigurator: TestMeshLink.() -> Unit = {},
): Harness {
    val session = testSession(isConnected = true, permissionLevel = RoomPermissionLevel.ADMIN)
    val remote = RemoteAdminTestHarness.create(
        scope = serviceScope,
        sessions = listOf(session),
        floodRouted = true,
        linkConfigurator = linkConfigurator,
    )
    trackedSettingsHarnesses.add(remote)
    return Harness(remote, session)
}

private class Harness(val remote: RemoteAdminTestHarness, val session: RemoteAdminTargetDto) {
    val nodeSession: TestMeshLink get() = remote.link
    val admin: RepeaterAdminService get() = remote.repeater

    fun advanceRustClock(deltaMs: Long) = remote.advanceRustClock(deltaMs)
}
