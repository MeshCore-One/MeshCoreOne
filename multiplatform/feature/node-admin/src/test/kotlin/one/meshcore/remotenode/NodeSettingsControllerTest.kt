package one.meshcore.remotenode

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeSettingsControllerTest {
    private fun adminActions(
        fetchClock: suspend () -> RemoteClockReading = { RemoteClockReading("06:40 - 18/4/2025 UTC", 1_744_958_400L) },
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

    private fun controller(
        sender: ScriptedCliSender,
        actions: NodeAdminActions = adminActions(),
        nowEpochSeconds: () -> Long = { 1_744_958_400L },
    ) = NodeSettingsController(sender.send, sender.send, actions, nowEpochSeconds)

    @Test
    fun fetchIdentityStoresValuesAndOriginals() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd ->
                when (cmd) {
                    "get name" -> "OldName"
                    "get lat" -> "1.0"
                    "get lon" -> "2.0"
                    else -> "OK"
                }
            }
        }
        val controller = controller(sender)
        controller.fetchIdentity()

        assertEquals("OldName", controller.name)
        assertEquals("OldName", controller.originalName)
        assertEquals(1.0, controller.originalLatitude)
        assertEquals(2.0, controller.originalLongitude)
        assertTrue(controller.identityLoaded)
        assertFalse(controller.identityError)
        assertFalse(controller.identitySettingsModified)
    }

    @Test
    fun fetchIdentityPreservesPromptPrefixedStatusLikeNames() = runTest {
        for (nodeName in listOf("OK", "OK - Relay", "ErrorHill", "ERR:North", "v2 (North)")) {
            val sender = ScriptedCliSender().apply {
                respond = { cmd ->
                    when (cmd) {
                        "get name" -> "> $nodeName"
                        "get lat" -> "> 1.0"
                        "get lon" -> "> 2.0"
                        else -> "OK"
                    }
                }
            }
            val controller = controller(sender)
            controller.fetchIdentity()
            assertEquals(nodeName, controller.name)
            assertEquals(nodeName, controller.originalName)
        }
    }

    @Test
    fun fetchIdentityTimeoutSetsErrorFlag() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd -> if (cmd == "get lat") throw RemoteNodeError.Timeout else "OK-ignored" }
        }
        val controller = controller(sender)
        controller.fetchIdentity()
        assertTrue(controller.identityError)
    }

    @Test
    fun applyIdentitySendsOnlyChangedFieldsAndUpdatesOriginals() = runTest {
        val getResponses = mapOf("get name" to "OldName", "get lat" to "1.0", "get lon" to "2.0")
        val sender = ScriptedCliSender().apply { respond = { cmd -> getResponses[cmd] ?: "OK" } }
        val controller = controller(sender)
        controller.fetchIdentity()
        sender.sent.clear()

        controller.name = "NewName"
        controller.longitude = 3.0
        val result = controller.applyIdentitySettings()

        assertIs<SettingsApplyResult.Applied>(result)
        assertContentEquals(listOf("set name NewName", "set lon 3.0"), sender.setCommands)
        assertEquals("NewName", controller.originalName)
        assertEquals(3.0, controller.originalLongitude)
    }

    @Test
    fun applyIdentityValidationFailureSendsNothing() = runTest {
        val sender = ScriptedCliSender()
        val controller = controller(sender)
        controller.name = "a".repeat(40)
        val result = controller.applyIdentitySettings()
        assertIs<SettingsApplyResult.InvalidFields>(result)
        assertTrue(controller.identityValidation!!.nameTooLong)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun applyIdentityPartialFailureWhenCommandNotOk() = runTest {
        val sender = ScriptedCliSender().apply { respond = { cmd -> if (cmd.startsWith("set")) "ERR: nope" else "OK" } }
        val controller = controller(sender)
        controller.name = "NewName"
        val result = controller.applyIdentitySettings()
        assertIs<SettingsApplyResult.PartialFailure>(result)
        assertEquals(null, controller.originalName)
    }

    @Test
    fun applyRadioRequiresAllFieldsLoaded() = runTest {
        val sender = ScriptedCliSender()
        val controller = controller(sender)
        assertIs<SettingsApplyResult.NotLoaded>(controller.applyRadioSettings())
    }

    @Test
    fun applyRadioSendsSingleRadioCommandAndClearsModified() = runTest {
        val sender = ScriptedCliSender()
        val controller = controller(sender).apply {
            frequency = 915.0
            bandwidth = 250.0
            spreadingFactor = 10
            codingRate = 5
        }
        val result = controller.applyRadioSettings()
        assertIs<SettingsApplyResult.Applied>(result)
        assertContentEquals(listOf("set radio 915.0,250.0,10,5"), sender.setCommands)
        assertFalse(controller.radioSettingsModified)
    }

    @Test
    fun applyRadioSendsFirmwareReportedValuesEvenWhenOffThePickerGrid() = runTest {
        val sender = ScriptedCliSender()
        val controller = controller(sender).apply {
            frequency = 915.0
            bandwidth = 137.0
            spreadingFactor = 13
            codingRate = 4
        }
        val result = controller.applyRadioSettings()
        assertIs<SettingsApplyResult.Applied>(result)
        assertContentEquals(listOf("set radio 915.0,137.0,13,4"), sender.setCommands)
        assertFalse(controller.radioSettingsModified)
    }

    @Test
    fun fetchRadioSnapsReportedBandwidthOntoTheOptionGrid() = runTest {
        val sender = ScriptedCliSender().apply { respond = { "915.0,7.799,10,5" } }
        val controller = controller(sender)
        controller.fetchRadioSettings()
        assertEquals(7.8, controller.bandwidth)
    }

    @Test
    fun contactInfoModifiedGatedOnLoaded() = runTest {
        val controller = controller(ScriptedCliSender())
        controller.ownerInfo = "typed before load"
        assertFalse(controller.contactInfoSettingsModified)
    }

    @Test
    fun passwordChangeBranches() = runTest {
        val sender = ScriptedCliSender()
        var passwordOutcome: Result<Unit> = Result.success(Unit)
        val controller = controller(
            sender,
            actions = adminActions(changeAdminPassword = { passwordOutcome.getOrThrow() }),
        )
        assertIs<PasswordApplyResult.Empty>(controller.changePassword())

        controller.newPassword = "abc"
        controller.confirmPassword = "xyz"
        assertIs<PasswordApplyResult.Mismatch>(controller.changePassword())

        controller.confirmPassword = "abc"
        passwordOutcome = Result.failure(RemoteNodeError.RadioCliRejected("denied"))
        assertIs<PasswordApplyResult.Failed>(controller.changePassword())
        assertEquals("abc", controller.newPassword)

        passwordOutcome = Result.success(Unit)
        assertIs<PasswordApplyResult.Applied>(controller.changePassword())
        assertEquals("", controller.newPassword)
    }

    @Test
    fun syncTimeClassifiesResponse() = runTest {
        val sender = ScriptedCliSender()
        var outcome: RemoteClockSyncOutcome = RemoteClockSyncOutcome.ClockAhead
        val controller = controller(sender, actions = adminActions(syncClock = { outcome }))
        assertIs<SyncTimeResult.ClockAhead>(controller.syncTime())
        outcome = RemoteClockSyncOutcome.Failed("denied")
        assertEquals(SyncTimeResult.Failed("denied"), controller.syncTime())
        outcome = RemoteClockSyncOutcome.Unexpected("WAT")
        assertEquals(SyncTimeResult.Unexpected("WAT"), controller.syncTime())
        outcome = RemoteClockSyncOutcome.Synced(null)
        assertIs<SyncTimeResult.Synced>(controller.syncTime())
    }

    @Test
    fun syncTimeOnOkWithClockTextUpdatesDeviceTimeAndDrift() = runTest {
        val clock = "15:35 - 14/8/2026 UTC"
        val node = 1_786_721_700L
        val sender = ScriptedCliSender()
        val controller = controller(
            sender,
            actions = adminActions(syncClock = { RemoteClockSyncOutcome.Synced(RemoteClockReading(clock, node)) }),
            nowEpochSeconds = { node },
        )

        assertIs<SyncTimeResult.Synced>(controller.syncTime())
        assertEquals(clock, controller.deviceTimeUtcString)
        assertEquals(node, controller.deviceTimeEpochSeconds)
        assertEquals(0.0, controller.clockDriftSeconds)
    }

    @Test
    fun syncTimeOnBareOkClearsDriftWithoutWipingTime() = runTest {
        val clock = "06:40 - 18/4/2025 UTC"
        val node = 1_744_958_400L
        val sender = ScriptedCliSender()
        val controller = controller(
            sender,
            actions = adminActions(syncClock = { RemoteClockSyncOutcome.Synced(null) }),
            nowEpochSeconds = { node + 10_000 },
        )
        controller.applyClockReading(RemoteClockReading(clock, node))
        assertEquals(-10_000.0, controller.clockDriftSeconds)

        assertIs<SyncTimeResult.Synced>(controller.syncTime())
        assertEquals(clock, controller.deviceTimeUtcString)
        assertEquals(null, controller.clockDriftSeconds)
    }

    @Test
    fun rebootTreatsTheExpectedNoReplyTimeoutAsSent() = runTest {
        val sender = ScriptedCliSender()
        val controller = controller(sender, actions = adminActions(reboot = { throw RemoteNodeError.Timeout }))

        assertIs<ActionResult.Sent>(controller.reboot())
    }

    @Test
    fun rebootReportsARealTransportFailure() = runTest {
        val sender = ScriptedCliSender()
        val controller = controller(sender, actions = adminActions(reboot = { throw RemoteNodeError.NotConnected }))
        assertIs<ActionResult.TransportError>(controller.reboot())
    }

    @Test
    fun sectionFetchesUseTheSharedDefaultCliWait() = runTest {
        val sender = ScriptedCliSender().apply { respond = { "1.0" } }
        controller(sender).fetchIdentity()

        assertEquals(RemoteOperationTimeoutPolicy.DEFAULT_CLI, sender.lastTimeout)
        assertTrue(sender.timeouts.all { it == RemoteOperationTimeoutPolicy.DEFAULT_CLI })
    }

    @Test
    fun fetchSettingsPreservesTypedNonTimeoutRemoteNodeErrors() = runTest {
        val errors = listOf(
            RemoteNodeError.PermissionDenied,
            RemoteNodeError.NotConnected,
            RemoteNodeError.DeviceLocked,
            RemoteNodeError.InvalidResponse,
            RemoteNodeError.Timeout,
        )
        for (expected in errors) {
            val sender = ScriptedCliSender().apply { respond = { throw expected } }
            val outcome = runSettingsFetchResult { controller(sender).sendAndWait("get radio") }
            val failed = assertIs<SettingsFetchResult.Failed>(outcome)
            assertEquals(expected, failed.error)

            val ctrl = controller(sender, actions = adminActions(fetchClock = { throw expected }))
            ctrl.fetchIdentity()
            assertTrue(ctrl.identityError)
            assertEquals(expected, ctrl.identityFailure)

            ctrl.fetchRadioSettings()
            assertTrue(ctrl.radioError)
            assertEquals(expected, ctrl.radioFailure)

            ctrl.fetchDeviceInfo()
            assertTrue(ctrl.deviceInfoError)
            assertEquals(expected, ctrl.deviceInfoFailure)

            ctrl.fetchContactInfo()
            assertTrue(ctrl.contactInfoError)
            assertEquals(expected, ctrl.contactInfoFailure)
        }
    }

    @Test
    fun fetchContactInfoClearsStaleErrorWhenPreFetchPopulatesOwnerInfo() = runTest {
        val sender = ScriptedCliSender().apply { respond = { throw RemoteNodeError.Timeout } }
        val ctrl = controller(sender)

        ctrl.fetchContactInfo()
        assertTrue(ctrl.contactInfoError)
        assertEquals(RemoteNodeError.Timeout, ctrl.contactInfoFailure)

        ctrl.onPreFetchNodeInfo = { ctrl.setNodeInfo(null, null, "ops@mesh") }
        ctrl.fetchContactInfo()

        assertFalse(ctrl.contactInfoError)
        assertNull(ctrl.contactInfoFailure)
        assertEquals("ops@mesh", ctrl.ownerInfo)
    }
}
