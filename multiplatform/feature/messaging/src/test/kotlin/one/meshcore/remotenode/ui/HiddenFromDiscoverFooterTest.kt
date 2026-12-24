package one.meshcore.remotenode.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import one.meshcore.model.Uuid
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.RepeaterSettingsController
import one.meshcore.remotenode.ScriptedCliSender
import one.meshcore.remotenode.behaviorIntervalFields
import one.meshcore.room.RoomSettingsController
import one.meshcore.room.behaviorIntervalFields
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HiddenFromDiscoverFooterTest {
    @Test
    fun bothZeroIntervalsAppendTheHiddenSentence() = runTest {
        val viewModel = viewModel()
        viewModel.setAdvertIntervalText("0")
        viewModel.setFloodAdvertIntervalText("0")

        assertTrue(viewModel.state.value.isHiddenFromDiscover)
        assertEquals(hiddenFooter, footer(viewModel.state.value.isHiddenFromDiscover))
        viewModel.cleanup()
    }

    @Test
    fun aNonZeroFloodIntervalKeepsTheBaseFooter() = runTest {
        val viewModel = viewModel()
        viewModel.setAdvertIntervalText("0")
        viewModel.setFloodAdvertIntervalText("1")

        assertFalse(viewModel.state.value.isHiddenFromDiscover)
        assertEquals(BASE_FOOTER, footer(viewModel.state.value.isHiddenFromDiscover))
        viewModel.cleanup()
    }

    @Test
    fun aNonZeroAdvertIntervalKeepsTheBaseFooter() = runTest {
        val viewModel = viewModel()
        viewModel.setAdvertIntervalText("60")
        viewModel.setFloodAdvertIntervalText("0")

        assertFalse(viewModel.state.value.isHiddenFromDiscover)
        assertEquals(BASE_FOOTER, footer(viewModel.state.value.isHiddenFromDiscover))
        viewModel.cleanup()
    }

    @Test
    fun anEmptyAdvertIntervalIsNotZero() = runTest {
        val viewModel = viewModel()
        viewModel.setAdvertIntervalText("")
        viewModel.setFloodAdvertIntervalText("0")

        assertFalse(viewModel.state.value.isHiddenFromDiscover)
        assertEquals(BASE_FOOTER, footer(viewModel.state.value.isHiddenFromDiscover))
        viewModel.cleanup()
    }

    @Test
    fun anEmptyFloodIntervalIsNotZero() = runTest {
        val viewModel = viewModel()
        viewModel.setAdvertIntervalText("0")
        viewModel.setFloodAdvertIntervalText("")

        assertFalse(viewModel.state.value.isHiddenFromDiscover)
        assertEquals(BASE_FOOTER, footer(viewModel.state.value.isHiddenFromDiscover))
        viewModel.cleanup()
    }

    @Test
    fun aLoadedZeroPairPublishesTheHiddenFlag() {
        val controller = repeaterController()
        controller.advertIntervalMinutes = null
        controller.floodAdvertIntervalHours = 0
        assertFalse(publishedHidden(controller))

        controller.advertIntervalMinutes = 0
        controller.floodAdvertIntervalHours = null
        assertFalse(publishedHidden(controller))

        controller.floodAdvertIntervalHours = 0
        assertTrue(publishedHidden(controller))
        assertEquals(hiddenFooter, footer(publishedHidden(controller)))
    }

    @Test
    fun aRoomAtZeroIntervalsDoesNotMarkHidden() {
        val sender = ScriptedCliSender()
        val room = RoomSettingsController(
            helper = NodeSettingsController(sender.send, sender.send),
        )
        room.advertIntervalMinutes = 0
        room.floodAdvertIntervalHours = 0

        assertFalse(room.behaviorIntervalFields().hiddenFromDiscover)
    }

    private fun CoroutineScope.viewModel() = NodeSettingsViewModel(
        scope = this,
        sessionId = Uuid.normalized("D1000000-0000-0000-0000-0000000000F1"),
        dependencies = NodeSettingsViewModel.Dependencies(repeaterAdminService = { null }),
    )
}

private fun repeaterController(): RepeaterSettingsController {
    val sender = ScriptedCliSender()
    return RepeaterSettingsController(
        helper = NodeSettingsController(sender.send, sender.send),
        sendCommand = sender.send,
        sendRawCommand = sender.send,
    )
}

private fun publishedHidden(controller: RepeaterSettingsController): Boolean =
    controller.behaviorIntervalFields().hiddenFromDiscover

private fun footer(hiddenFromDiscover: Boolean): String =
    repeaterBehaviorFooter(BASE_FOOTER, HIDDEN_SENTENCE, hiddenFromDiscover)

private const val BASE_FOOTER = "base footer"
private const val HIDDEN_SENTENCE = "hidden sentence"
private val hiddenFooter = "$BASE_FOOTER\n\n$HIDDEN_SENTENCE"
