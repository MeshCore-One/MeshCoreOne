package one.meshcore.room.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.remotenode.NodeAdminActions
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.NodeSettingsValidation
import one.meshcore.remotenode.RemoteAdvertOutcome
import one.meshcore.remotenode.RemoteClockReading
import one.meshcore.remotenode.RemoteClockSyncOutcome
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.ScriptedCliSender
import one.meshcore.remotenode.ui.APPLY_SUCCESS_FLASH_MS
import one.meshcore.remotenode.ui.ApplyBanner
import one.meshcore.remotenode.ui.RemoteMutation
import one.meshcore.room.RoomAccessActions
import one.meshcore.room.RoomSettingsController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class RoomSettingsViewModelTest {
    @Test
    fun localDraftEditsAndCollapsedSectionsKeepRadioQuiet() = runTest {
        val quiet = quietRoomSettings()
        val vm = quiet.vm
        vm.setSecurityExpanded(true)
        vm.setDeviceActionsExpanded(true)
        vm.setShowRebootConfirm(false)
        vm.setRoomAccessExpanded(false)
        vm.setName("Lobby")
        vm.setLatitudeText("39.952")
        vm.setLongitudeText("-75.165")
        vm.setLocationFromPicker(40.0, -75.0)
        vm.setOwnerInfo("west gate")
        vm.setNewPassword("northdoor")
        vm.setConfirmPassword("sidegate")
        vm.setAllowReadOnly(true)
        vm.setGuestPassword("lobby")
        vm.setFrequencyText("910.525")
        vm.setBandwidth(62.5)
        vm.setSpreadingFactor(9)
        vm.setCodingRate(5)
        vm.setAdvertIntervalText("90")
        vm.setFloodAdvertIntervalText("12")
        vm.setFloodMaxHopsText("4")
        runCurrent()

        quiet.assertStillQuiet()
        val state = vm.state.value
        assertEquals("Lobby", state.identity.name)
        assertEquals("40.0", state.identity.latitudeText)
        assertEquals("-75.0", state.identity.longitudeText)
        assertEquals("west gate", state.contactInfo.ownerInfo)
        assertEquals("lobby", state.roomAccess.guestPassword)
        assertEquals("910.525", state.radio.frequencyText)
        assertEquals("62.5", state.radio.bandwidthText)
        assertEquals("9", state.radio.spreadingFactorText)
        assertEquals("5", state.radio.codingRateText)
        assertFalse(state.identity.modified)
        assertFalse(state.roomAccess.modified)
        assertFalse(state.radio.modified)
        assertFalse(state.behavior.modified)
    }

    @Test
    fun identitySectionLoadsRenamesAndRejectsOverlongName() = runTest {
        val sender = scriptedSender(mapOf("get name" to "Old Room", "get lat" to "1.0", "get lon" to "2.0"))
        val vm = RoomSettingsViewModel(backgroundScope, controller(sender))

        vm.setIdentityExpanded(true)
        runCurrent()
        assertTrue(vm.state.value.identity.load.loaded)
        assertEquals("Old Room", vm.state.value.identity.name)

        vm.setName("x".repeat(MAX_USABLE_NAME_BYTES + 1))
        vm.applyIdentity()
        runCurrent()
        assertTrue(vm.state.value.identity.validation?.nameTooLong == true)
        assertTrue(sender.sent.none { it.startsWith("set name") })
        assertNull(vm.state.value.applyBanner)

        vm.setName("New Room")
        vm.applyIdentity()
        runCurrent()

        assertTrue(sender.sent.contains("set name New Room"))
        assertNull(vm.state.value.applyBanner)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.IDENTITY))
        advanceTimeBy(APPLY_SUCCESS_FLASH_MS)
        runCurrent()
        assertFalse(vm.state.value.isFlashing(RemoteMutation.IDENTITY))
    }

    @Test
    fun contactInfoSectionLoadsAppliesAndFlagsLengthCap() = runTest {
        val sender = scriptedSender(mapOf("get owner.info" to "Village hall"))
        val vm = RoomSettingsViewModel(backgroundScope, controller(sender))

        vm.setContactInfoExpanded(true)
        runCurrent()
        assertEquals("Village hall", vm.state.value.contactInfo.ownerInfo)

        vm.setOwnerInfo("x".repeat(NodeSettingsValidation.OWNER_INFO_MAX_LENGTH))
        assertFalse(vm.state.value.contactInfo.ownerInfoTooLong)
        vm.setOwnerInfo("x".repeat(NodeSettingsValidation.OWNER_INFO_MAX_LENGTH + 1))
        assertTrue(vm.state.value.contactInfo.ownerInfoTooLong)

        vm.setOwnerInfo("Village hall, back room")
        vm.applyContactInfo()
        runCurrent()

        assertTrue(sender.sent.any { it.startsWith("set owner.info ") })
        assertTrue(vm.state.value.isFlashing(RemoteMutation.CONTACT_INFO))
        assertNull(vm.state.value.applyBanner)
    }

    @Test
    fun deviceInfoSectionShowsFirmwareAndClock() = runTest {
        val sender = scriptedSender(mapOf("ver" to "v1.2.3"))
        val expectedEpoch = 1_785_146_400L
        val vm = RoomSettingsViewModel(
            backgroundScope,
            controller(
                sender,
                adminActions = defaultAdminActions(
                    fetchClock = { RemoteClockReading("10:00 - 27/7/2026 UTC", expectedEpoch) },
                ),
            ),
        )

        vm.setDeviceInfoExpanded(true)
        runCurrent()

        assertTrue(vm.state.value.deviceInfo.load.loaded)
        assertEquals("v1.2.3", vm.state.value.deviceInfo.firmwareVersion)
        assertEquals("10:00 - 27/7/2026 UTC", vm.state.value.deviceInfo.deviceTimeUtc)
        assertEquals(expectedEpoch, vm.state.value.deviceInfo.deviceTimeEpochSeconds)
    }

    @Test
    fun loadOpenSectionsLeavesRadioQuietUntilExpandedAndAppliesParams() = runTest {
        val sender = scriptedSender(mapOf("get radio" to "915.0,250.0,10,5"))
        val vm = RoomSettingsViewModel(backgroundScope, controller(sender))
        vm.loadOpenSections()
        runCurrent()
        assertFalse(vm.state.value.radio.load.loaded)
        assertEquals(0, sender.sent.size)

        vm.setRadioExpanded(true)
        runCurrent()
        assertEquals("915.0", vm.state.value.radio.frequencyText)
        assertEquals("250", vm.state.value.radio.bandwidthText)

        vm.setFrequencyText("869.5")
        vm.setBandwidth(125.0)
        vm.setSpreadingFactor(9)
        vm.setCodingRate(5)
        vm.applyRadio()
        runCurrent()

        assertTrue(sender.sent.contains("set radio 869.5,125.0,9,5"))
        assertEquals("125", vm.state.value.radio.bandwidthText)
        assertEquals(ApplyBanner.RadioApplied, vm.state.value.applyBanner)
    }

    @Test
    fun cleanupRejectsLaterDeviceActions() = runTest {
        val sender = scriptedSender(emptyMap())
        val vm = RoomSettingsViewModel(backgroundScope, controller(sender))

        vm.cleanup()
        vm.sendAdvert()
        vm.syncTime()
        vm.confirmReboot()
        runCurrent()

        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun securitySectionChangesTheAdminPassword() = runTest {
        val changed = mutableListOf<String>()
        val sender = scriptedSender(emptyMap())
        val vm = RoomSettingsViewModel(
            backgroundScope,
            controller(
                sender,
                adminActions = defaultAdminActions(changeAdminPassword = { changed += it }),
            ),
        )

        vm.setNewPassword("hunter2")
        vm.setConfirmPassword("hunter2")
        vm.changePassword()
        runCurrent()

        assertEquals(listOf("hunter2"), changed)
        assertEquals("", vm.state.value.security.newPassword)
        assertEquals("", vm.state.value.security.confirmPassword)
        assertNull(vm.state.value.applyBanner)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.PASSWORD))
        advanceTimeBy(APPLY_SUCCESS_FLASH_MS)
        runCurrent()
        assertFalse(vm.state.value.isFlashing(RemoteMutation.PASSWORD))
    }

    @Test
    fun deviceActionsSendAdvertSyncTimeAndReboot() = runTest {
        val actions = mutableListOf<String>()
        val sender = ScriptedCliSender()
        val vm = RoomSettingsViewModel(
            backgroundScope,
            controller(
                sender,
                adminActions = defaultAdminActions(
                    syncClock = {
                        actions += "sync"
                        RemoteClockSyncOutcome.Synced(null)
                    },
                    forceAdvert = {
                        actions += "advert"
                        RemoteAdvertOutcome.Sent
                    },
                    reboot = {
                        actions += "reboot"
                        throw RemoteNodeError.Timeout
                    },
                ),
            ),
        )

        vm.sendAdvert()
        runCurrent()
        assertEquals(ApplyBanner.AdvertSent, vm.state.value.applyBanner)

        vm.syncTime()
        runCurrent()
        assertEquals(ApplyBanner.TimeSynced, vm.state.value.applyBanner)

        vm.setShowRebootConfirm(true)
        vm.confirmReboot()
        runCurrent()
        assertFalse(vm.state.value.showRebootConfirm)
        assertTrue(vm.state.value.sessionEnded)
        assertEquals(ApplyBanner.RebootSent, vm.state.value.applyBanner)
        assertEquals(listOf("advert", "sync", "reboot"), actions)
    }

    @Test
    fun confirmRebootDisconnectsSessionAndReportsNoServiceWhenAdminMissing() = runTest {
        val missing = RoomSettingsViewModel(
            backgroundScope,
            controller(scriptedSender(emptyMap())),
            roomAdminService = { null },
        )
        missing.confirmReboot()
        runCurrent()
        assertEquals(ApplyBanner.NoService, missing.state.value.applyBanner)
        assertFalse(missing.state.value.sessionEnded)

        var disconnected = false
        var actionCalls = 0
        val sender = ScriptedCliSender()
        val vm = RoomSettingsViewModel(
            backgroundScope,
            controller(
                sender,
                adminActions = defaultAdminActions(
                    forceAdvert = {
                        actionCalls += 1
                        RemoteAdvertOutcome.Sent
                    },
                    reboot = {
                        actionCalls += 1
                        throw RemoteNodeError.Timeout
                    },
                ),
            ),
            onRebootDisconnect = { disconnected = true },
        )
        vm.confirmReboot()
        runCurrent()

        assertTrue(disconnected)
        assertTrue(vm.state.value.sessionEnded)
        assertEquals(ApplyBanner.RebootSent, vm.state.value.applyBanner)
        val callsAfterReboot = actionCalls
        vm.sendAdvert()
        runCurrent()
        assertEquals(callsAfterReboot, actionCalls)
    }

    @Test
    fun deniedAdvertSurfacesFirmwareError() = runTest {
        val sender = scriptedSender(emptyMap())
        val vm = RoomSettingsViewModel(
            backgroundScope,
            controller(
                sender,
                adminActions = defaultAdminActions(forceAdvert = { RemoteAdvertOutcome.Failed("denied") }),
            ),
        )

        vm.sendAdvert()
        runCurrent()

        assertEquals(ApplyBanner.FirmwareError("denied"), vm.state.value.applyBanner)
    }

    @Test
    fun roomAccessApplyAndPartialTimeoutBehavior() = runTest {
        val writes = mutableListOf<String>()
        val vm = RoomSettingsViewModel(
            backgroundScope,
            controller(
                ScriptedCliSender(),
                roomAccessActions = RoomAccessActions(
                    getGuestPassword = { "secret" },
                    setGuestPassword = { writes += "guest:$it" },
                    getAllowReadOnly = { throw RemoteNodeError.Timeout },
                    setAllowReadOnly = { writes += "ro:$it" },
                ),
            ),
        )

        vm.setRoomAccessExpanded(true)
        runCurrent()

        assertTrue(vm.state.value.roomAccess.load.loaded)
        assertEquals("secret", vm.state.value.roomAccess.guestPassword)
        assertNull(vm.state.value.roomAccess.allowReadOnly)
        assertTrue(vm.state.value.roomAccess.load.hasError)
        assertFalse(roomAccessFieldEnabled(valueLoaded = false, isApplying = false))

        vm.setGuestPassword("new")
        vm.setAllowReadOnly(true)
        vm.applyRoomAccess()
        runCurrent()

        assertEquals(listOf("guest:new", "ro:true"), writes)
        assertNull(vm.state.value.applyBanner)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.ROOM_ACCESS))
        advanceTimeBy(APPLY_SUCCESS_FLASH_MS)
        runCurrent()
        assertFalse(vm.state.value.isFlashing(RemoteMutation.ROOM_ACCESS))
    }

    @Test
    fun behaviorValidationBlocksOutOfRangeAndValidApplyFlashesSuccess() = runTest {
        val sender = scriptedSender(
            mapOf(
                "get advert.interval" to "120",
                "get flood.advert.interval" to "24",
                "get flood.max" to "8",
            ),
        )
        val vm = RoomSettingsViewModel(backgroundScope, controller(sender))

        vm.setBehaviorExpanded(true)
        runCurrent()

        vm.setAdvertIntervalText("1")
        vm.setFloodMaxHopsText("65")
        vm.applyBehavior()
        runCurrent()
        assertTrue(vm.state.value.behavior.validation?.advertIntervalInvalid == true)
        assertTrue(vm.state.value.behavior.validation?.floodMaxHopsInvalid == true)
        assertTrue(sender.sent.none { it.startsWith("set ") })
        assertNull(vm.state.value.applyBanner)

        vm.setAdvertIntervalText("120")
        vm.setFloodMaxHopsText("10")
        vm.applyBehavior()
        runCurrent()

        assertTrue(sender.sent.contains("set flood.max 10"))
        assertNull(vm.state.value.applyBanner)
        assertTrue(vm.state.value.isFlashing(RemoteMutation.BEHAVIOR))
        advanceTimeBy(APPLY_SUCCESS_FLASH_MS)
        runCurrent()
        assertFalse(vm.state.value.isFlashing(RemoteMutation.BEHAVIOR))
    }

    @Test
    fun timelyFloodAdvertReplyDoesNotPublishAsAdvertInterval() = runTest {
        withConnectedRoomHarness { (rig, session, vm) ->
            vm.loadBehavior()
            advanceRustUntil(rig, CLI_TIMEOUT_STEP) {
                rig.link.sendCommandCalls.lastOrNull()?.second?.endsWith("get flood.advert.interval") == true
            }
            answerRustCli(rig, session.publicKey, "get flood.advert.interval", "2")
            answerRustCli(rig, session.publicKey, "get flood.max", "3")
            awaitCondition { !vm.state.value.behavior.load.isLoading }

            assertEquals("", vm.state.value.behavior.advertIntervalText)
            assertEquals("2", vm.state.value.behavior.floodAdvertIntervalText)
            assertEquals("3", vm.state.value.behavior.floodMaxHopsText)
            assertTrue(vm.state.value.behavior.load.hasError)

            rig.link.emitCliResponse("3", session.publicKey.copyOf(6))
            runCurrent()

            assertEquals("", vm.state.value.behavior.advertIntervalText)
            assertEquals("2", vm.state.value.behavior.floodAdvertIntervalText)
            assertEquals("3", vm.state.value.behavior.floodMaxHopsText)
            assertTrue(vm.state.value.behavior.load.hasError)
            assertFalse(vm.state.value.behavior.modified)
        }
    }

    @Test
    fun timelyGuestPasswordDoesNotPublishAsAdvertInterval() = runTest {
        withConnectedRoomHarness { (rig, session, vm) ->
            vm.loadBehavior()
            advanceRustUntil(rig, CLI_TIMEOUT_STEP) {
                rig.link.sendCommandCalls.lastOrNull()?.second?.endsWith("get flood.advert.interval") == true
            }
            answerRustCli(rig, session.publicKey, "get flood.advert.interval", "2")
            answerRustCli(rig, session.publicKey, "get flood.max", "3")
            awaitCondition { !vm.state.value.behavior.load.isLoading }
            assertEquals("", vm.state.value.behavior.advertIntervalText)

            vm.loadRoomAccess()
            answerRustCli(rig, session.publicKey, "get guest.password", "120")
            awaitCondition {
                rig.link.sendCommandCalls.lastOrNull()?.second?.endsWith("get allow.read.only") == true
            }
            advanceRustUntil(rig, CLI_TIMEOUT_STEP) { !vm.state.value.roomAccess.load.isLoading }

            assertEquals("120", vm.state.value.roomAccess.guestPassword)
            assertEquals("", vm.state.value.behavior.advertIntervalText)
            assertNull(vm.state.value.roomAccess.allowReadOnly)
            assertEquals("2", vm.state.value.behavior.floodAdvertIntervalText)
            assertEquals("3", vm.state.value.behavior.floodMaxHopsText)
        }
    }

    @Test
    fun okGuestPasswordPublishesEmptyAndAllowsFollowingReadOnly() = runTest {
        withConnectedRoomHarness { (rig, session, vm) ->
            vm.loadRoomAccess()
            answerRustCli(rig, session.publicKey, "get guest.password", "OK")
            answerRustCli(rig, session.publicKey, "get allow.read.only", "on")
            awaitCondition { !vm.state.value.roomAccess.load.isLoading }

            assertEquals("", vm.state.value.roomAccess.guestPassword)
            assertEquals(true, vm.state.value.roomAccess.allowReadOnly)
            assertFalse(vm.state.value.roomAccess.load.hasError)
        }
    }

    @Test
    fun syncTimeOverRustCliSendsHostEpoch() = runTest {
        withConnectedRoomHarness { (rig, session, vm) ->
            val sentBefore = rig.link.sendCommandCalls.size
            vm.syncTime()
            awaitCondition { rig.link.sendCommandCalls.size == sentBefore + 1 }

            val command = rig.link.sendCommandCalls.last().second
            val marker = "time "
            assertTrue(command.contains(marker))
            assertFalse(command.contains("clock sync"))
            val epoch = command.substringAfterLast(marker)
            assertTrue(epoch.isNotEmpty() && epoch.all { it.isDigit() })
            val prefix = command.removeSuffix(marker + epoch)
            rig.link.emitCliResponse("${prefix}OK", session.publicKey.copyOf(6))
            awaitCondition { !vm.state.value.isMutating(RemoteMutation.TIME_SYNC) }

            assertEquals(ApplyBanner.TimeSynced, vm.state.value.applyBanner)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun TestScope.withConnectedRoomHarness(block: suspend (RoomHarness) -> Unit) {
    openConnectedRoomRig(
        contacts = listOf(roomWireContact(outPathLength = ROOM_FLOOD_PATH_LENGTH)),
        loginPermissionRaw = ROOM_ACL_ADMIN,
    ).use { rig ->
        val session = rig.joinRoom()
        val service = rig.services.roomAdminService
        val send: suspend (String, Duration) -> String = { command, timeout ->
            service.sendCommand(session.id, command, timeout)
        }
        val raw: suspend (String, Duration) -> String = { command, timeout ->
            service.sendRawCommand(session.id, command, timeout)
        }
        val settings = RoomSettingsController(
            NodeSettingsController(
                send,
                raw,
                NodeAdminActions(
                    fetchClock = { service.fetchClock(session.id) },
                    syncClock = { service.syncClock(session.id) },
                    forceAdvert = { service.forceAdvert(session.id) },
                    changeAdminPassword = { pwd -> service.changeAdminPassword(session.id, pwd) },
                    reboot = { service.reboot(session.id) },
                ),
            ),
            RoomAccessActions(
                getGuestPassword = { service.getGuestPassword(session.id) },
                setGuestPassword = { pwd -> service.setGuestPassword(session.id, pwd) },
                getAllowReadOnly = { service.getAllowReadOnly(session.id) },
                setAllowReadOnly = { allow -> service.setAllowReadOnly(session.id, allow) },
            ),
        )
        val vm = RoomSettingsViewModel(backgroundScope, settings, roomAdminService = { service })
        runCurrent()
        try {
            block(RoomHarness(rig, session, vm))
        } finally {
            vm.close()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun TestScope.answerRustCli(
    rig: ConnectedRoomRustRig,
    publicKey: ByteArray,
    expectedBody: String,
    reply: String,
) {
    awaitCondition { rig.link.sendCommandCalls.lastOrNull()?.second?.endsWith(expectedBody) == true }
    val wireCommand = rig.link.sendCommandCalls.last().second
    val wirePrefix = wireCommand.removeSuffix(expectedBody)
    rig.link.emitCliResponse(wirePrefix + reply, publicKey.copyOf(6))
    runCurrent()
}

private data class RoomHarness(
    val rig: ConnectedRoomRustRig,
    val session: RoomMembershipDto,
    val vm: RoomSettingsViewModel,
)

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.quietRoomSettings(): QuietRoomSettings {
    val sender = scriptedSender(emptyMap())
    var serviceReads = 0
    val vm = RoomSettingsViewModel(
        backgroundScope,
        controller(sender),
        roomAdminService = {
            serviceReads += 1
            null
        },
    )
    runCurrent()
    val serviceAfterInit = serviceReads
    assertEquals(0, serviceAfterInit)
    assertTrue(sender.sent.isEmpty())
    return QuietRoomSettings(sender, vm, serviceAfterInit) { serviceReads }
}

private class QuietRoomSettings(
    private val sender: ScriptedCliSender,
    val vm: RoomSettingsViewModel,
    private val serviceAfterInit: Int,
    private val serviceReads: () -> Int,
) {
    fun assertStillQuiet() {
        assertEquals(serviceAfterInit, serviceReads())
        assertTrue(sender.sent.isEmpty())
    }
}

private fun controller(
    sender: ScriptedCliSender,
    adminActions: NodeAdminActions = defaultAdminActions(),
    roomAccessActions: RoomAccessActions = defaultRoomAccessActions(),
): RoomSettingsController = RoomSettingsController(
    NodeSettingsController(sender.send, sender.send, adminActions),
    roomAccessActions,
)

private fun defaultAdminActions(
    fetchClock: suspend () -> RemoteClockReading = { RemoteClockReading("00:00 - 1/1/2026 UTC", 0L) },
    syncClock: suspend () -> RemoteClockSyncOutcome = { RemoteClockSyncOutcome.Synced(null) },
    forceAdvert: suspend () -> RemoteAdvertOutcome = { RemoteAdvertOutcome.Sent },
    changeAdminPassword: suspend (String) -> Unit = {},
    reboot: suspend () -> Unit = {},
) = NodeAdminActions(
    fetchClock = fetchClock,
    syncClock = syncClock,
    forceAdvert = forceAdvert,
    changeAdminPassword = changeAdminPassword,
    reboot = reboot,
)

private fun defaultRoomAccessActions() = RoomAccessActions(
    getGuestPassword = { "" },
    setGuestPassword = {},
    getAllowReadOnly = { false },
    setAllowReadOnly = {},
)

private fun scriptedSender(responses: Map<String, String>): ScriptedCliSender =
    ScriptedCliSender().apply { respond = { cmd -> responses[cmd] ?: "OK" } }

private val CLI_TIMEOUT_STEP = 11.seconds
