package one.meshcore.room

import kotlinx.coroutines.test.runTest
import one.meshcore.remotenode.NodeAdminActions
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.RemoteAdvertOutcome
import one.meshcore.remotenode.RemoteClockReading
import one.meshcore.remotenode.RemoteClockSyncOutcome
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.ScriptedCliSender
import one.meshcore.remotenode.SettingsApplyResult
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RoomSettingsControllerTest {
    private fun controller(
        sender: ScriptedCliSender,
        guestPassword: String = "",
        allowReadOnly: Boolean = false,
        onSetGuestPassword: (String) -> Unit = {},
        onSetAllowReadOnly: (Boolean) -> Unit = {},
    ): RoomSettingsController {
        val helper = NodeSettingsController(
            sender.send,
            sender.send,
            NodeAdminActions(
                fetchClock = { RemoteClockReading("00:00 - 1/1/2026 UTC", 0L) },
                syncClock = { RemoteClockSyncOutcome.Synced(null) },
                forceAdvert = { RemoteAdvertOutcome.Sent },
                changeAdminPassword = {},
                reboot = {},
            ),
        )
        return RoomSettingsController(
            helper,
            RoomAccessActions(
                getGuestPassword = { guestPassword },
                setGuestPassword = onSetGuestPassword,
                getAllowReadOnly = { allowReadOnly },
                setAllowReadOnly = onSetAllowReadOnly,
            ),
        )
    }

    @Test
    fun fetchRoomAccessStoresGuestPasswordAndReadOnly() = runTest {
        val controller = controller(ScriptedCliSender(), guestPassword = "s3cret", allowReadOnly = true)
        controller.fetchRoomAccess()

        assertEquals("s3cret", controller.guestPassword)
        assertEquals(true, controller.allowReadOnly)
        assertTrue(controller.roomAccessLoaded)
        assertFalse(controller.roomAccessModified)
    }

    @Test
    fun fetchRoomAccessSupportsEmptyPassword() = runTest {
        val controller = controller(ScriptedCliSender(), guestPassword = "", allowReadOnly = false)
        controller.fetchRoomAccess()

        assertEquals("", controller.guestPassword)
        assertEquals(false, controller.allowReadOnly)
    }

    @Test
    fun applyRoomAccessSendsOnlyChangedFields() = runTest {
        val writes = mutableListOf<String>()
        val controller = controller(
            ScriptedCliSender(),
            guestPassword = "old",
            allowReadOnly = false,
            onSetGuestPassword = { writes += "guest:$it" },
            onSetAllowReadOnly = { writes += "ro:$it" },
        )
        controller.fetchRoomAccess()

        controller.guestPassword = "new"
        val result = controller.applyRoomAccess()

        assertIs<SettingsApplyResult.Applied>(result)
        assertContentEquals(listOf("guest:new"), writes)
    }

    @Test
    fun applyRoomAccessPartialFailureWhenSetRejected() = runTest {
        val writes = mutableListOf<String>()
        val controller = controller(
            ScriptedCliSender(),
            guestPassword = "old",
            allowReadOnly = false,
            onSetGuestPassword = {
                writes += "guest:$it"
                throw RemoteNodeError.RadioCliRejected("denied")
            },
            onSetAllowReadOnly = { writes += "ro:$it" },
        )
        controller.fetchRoomAccess()

        controller.guestPassword = "new"
        controller.allowReadOnly = true
        val result = controller.applyRoomAccess()

        assertIs<SettingsApplyResult.PartialFailure>(result)
        assertContentEquals(listOf("guest:new", "ro:true"), writes)
    }

    @Test
    fun roomAccessModifiedTracksEdits() = runTest {
        val controller = controller(ScriptedCliSender(), guestPassword = "old", allowReadOnly = false)
        controller.fetchRoomAccess()
        assertFalse(controller.roomAccessModified)

        controller.allowReadOnly = true
        assertTrue(controller.roomAccessModified)
    }

    @Test
    fun fetchBehaviorStoresValues() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd ->
                when (cmd) {
                    "get advert.interval" -> "120"
                    "get flood.advert.interval" -> "24"
                    "get flood.max" -> "8"
                    else -> "OK"
                }
            }
        }
        val controller = controller(sender)
        controller.fetchBehaviorSettings()

        assertEquals(120, controller.advertIntervalMinutes)
        assertEquals(24, controller.floodAdvertIntervalHours)
        assertEquals(8, controller.floodMaxHops)
        assertTrue(controller.behaviorLoaded)
        assertFalse(controller.behaviorSettingsModified)
    }

    @Test
    fun applyBehaviorSendsOnlyChangedFields() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd ->
                when (cmd) {
                    "get advert.interval" -> "120"
                    "get flood.advert.interval" -> "24"
                    "get flood.max" -> "8"
                    else -> "OK"
                }
            }
        }
        val controller = controller(sender)
        controller.fetchBehaviorSettings()
        sender.sent.clear()

        controller.floodMaxHops = 10
        val result = controller.applyBehaviorSettings()

        assertIs<SettingsApplyResult.Applied>(result)
        assertContentEquals(listOf("set flood.max 10"), sender.setCommands)
    }

    @Test
    fun applyBehaviorValidationFailureSendsNothing() = runTest {
        val sender = ScriptedCliSender()
        val controller = controller(sender)
        controller.advertIntervalMinutes = 30_000
        val result = controller.applyBehaviorSettings()

        assertIs<SettingsApplyResult.InvalidFields>(result)
        assertTrue(sender.sent.isEmpty())
    }
}
