package one.meshcore.room

import kotlinx.coroutines.test.runTest
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.ScriptedCliSender
import one.meshcore.remotenode.SettingsApplyResult
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RoomSettingsControllerTest {
    private fun controller(sender: ScriptedCliSender): RoomSettingsController {
        val helper = NodeSettingsController(sender.send, sender.send)
        return RoomSettingsController(helper)
    }

    @Test
    fun fetchRoomAccessStoresGuestPasswordAndReadOnly() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd ->
                when (cmd) {
                    "get guest.password" -> "> s3cret"
                    "get allow.read.only" -> "on"
                    else -> "OK"
                }
            }
        }
        val controller = controller(sender)
        controller.fetchRoomAccess()

        assertEquals("s3cret", controller.guestPassword)
        assertEquals(true, controller.allowReadOnly)
        assertTrue(controller.roomAccessLoaded)
        assertFalse(controller.roomAccessModified)
    }

    @Test
    fun fetchRoomAccessStatusWordMeansEmptyPassword() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd -> if (cmd == "get allow.read.only") "off" else "OK" }
        }
        val controller = controller(sender)
        controller.fetchRoomAccess()

        assertEquals("", controller.guestPassword)
        assertEquals(false, controller.allowReadOnly)
    }

    @Test
    fun fetchRoomAccessBlankPromptMeansEmptyGuestPasswordAndPreservesPromptedStatusWords() = runTest {
        val blankSender = ScriptedCliSender().apply {
            respond = { cmd -> if (cmd == "get guest.password") "> " else "> off" }
        }
        val blankController = controller(blankSender)
        blankController.fetchRoomAccess()
        assertEquals("", blankController.guestPassword)
        assertEquals(false, blankController.allowReadOnly)

        val okPasswordSender = ScriptedCliSender().apply {
            respond = { cmd -> if (cmd == "get guest.password") "> OK" else "> on" }
        }
        val okPasswordController = controller(okPasswordSender)
        okPasswordController.fetchRoomAccess()
        assertEquals("OK", okPasswordController.guestPassword)
        assertEquals(true, okPasswordController.allowReadOnly)
    }

    @Test
    fun applyRoomAccessSendsOnlyChangedFields() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd ->
                when (cmd) {
                    "get guest.password" -> "> old"
                    "get allow.read.only" -> "off"
                    else -> "OK"
                }
            }
        }
        val controller = controller(sender)
        controller.fetchRoomAccess()
        sender.sent.clear()

        controller.guestPassword = "new"
        val result = controller.applyRoomAccess()

        assertIs<SettingsApplyResult.Applied>(result)
        assertContentEquals(listOf("set guest.password new"), sender.setCommands)
    }

    @Test
    fun applyRoomAccessPartialFailureWhenSetRejected() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd ->
                when {
                    cmd == "get guest.password" -> "> old"
                    cmd == "get allow.read.only" -> "off"
                    cmd.startsWith("set guest.password") -> "ERROR"
                    else -> "OK"
                }
            }
        }
        val controller = controller(sender)
        controller.fetchRoomAccess()

        controller.guestPassword = "new"
        controller.allowReadOnly = true
        val result = controller.applyRoomAccess()

        assertIs<SettingsApplyResult.PartialFailure>(result)
        assertContentEquals(
            listOf("set guest.password new", "set allow.read.only on"),
            sender.setCommands,
        )
    }

    @Test
    fun roomAccessModifiedTracksEdits() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd -> if (cmd == "get guest.password") "> old" else "off" }
        }
        val controller = controller(sender)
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
