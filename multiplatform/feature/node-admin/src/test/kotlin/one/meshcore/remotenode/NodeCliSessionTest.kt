package one.meshcore.remotenode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import one.meshcore.cli.CliRemoteTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class NodeCliSessionTest {
    private val messages = NodeCliMessages(
        bannerConnected = { "connected: $it" },
        bannerHint = "type a command",
        cancelled = "cancelled",
        rebootSent = "reboot sent",
        powerOffSent = "Power off command sent",
        promptSuffix = ">",
        help = listOf("help line 1", "help line 2"),
    )

    private fun session(send: suspend (String, Duration) -> String = { _, _ -> "" }) =
        NodeCliSession(sessionName = "NodeA", messages = { messages }, sendRawCommand = send)

    @Test
    fun bannerAppearsOnConstruction() {
        val cli = session()
        assertEquals(3, cli.outputLines.size)
        assertEquals("connected: NodeA", cli.outputLines[0].text)
        assertEquals("type a command", cli.outputLines[1].text)
        assertEquals("", cli.outputLines[2].text)
    }

    @Test
    fun promptReflectsWaitingState() {
        val cli = session()
        assertEquals("@NodeA> ", cli.promptText)
    }

    @Test
    fun emptyCommandEchoesTrimmedPrompt() = runTest {
        val cli = session()
        cli.executeCommand("   ")
        assertEquals("@NodeA>", cli.outputLines.last().text)
        assertEquals(CLIOutputType.COMMAND, cli.outputLines.last().type)
    }

    @Test
    fun helpPrintsHelpBlock() = runTest {
        val cli = session()
        cli.executeCommand("help")
        val texts = cli.outputLines.map { it.text }
        assertTrue(texts.containsAll(listOf("help line 1", "help line 2")))
    }

    @Test
    fun helpPrintsHelpAndDoesNotSend() = runTest {
        val sent = mutableListOf<String>()
        val cli = session { command, _ ->
            sent += command
            ""
        }
        cli.executeCommand("help")
        val texts = cli.outputLines.map { it.text }
        assertTrue(texts.containsAll(listOf("help line 1", "help line 2")))
        assertEquals(emptyList(), sent)
    }

    @Test
    fun clearEmptiesBuffer() = runTest {
        val cli = session()
        cli.executeCommand("clear")
        assertTrue(cli.outputLines.isEmpty())
    }

    @Test
    fun clearEmptiesOutputAndDoesNotSend() = runTest {
        val sent = mutableListOf<String>()
        val cli = session { command, _ ->
            sent += command
            ""
        }
        cli.executeCommand("help")
        cli.executeCommand("clear")
        assertTrue(cli.outputLines.isEmpty())
        assertEquals(emptyList(), sent)
    }

    @Test
    fun clearStatsSendsTheRawCommand() = runTest {
        val sent = mutableListOf<String>()
        val cli = session { command, _ ->
            sent += command
            ""
        }
        cli.executeCommand("clear stats")
        assertEquals(listOf("clear stats"), sent)
    }

    @Test
    fun rebootSendsWithTwoSecondTimeoutAndTreatsTimeoutAsSuccess() = runTest {
        val sent = mutableListOf<Pair<String, Duration>>()
        val cli = session { command, timeout ->
            sent += command to timeout
            throw RemoteNodeError.Timeout
        }
        cli.executeCommand("reboot")
        assertEquals(listOf("reboot" to 2.seconds), sent)
        assertEquals("reboot sent", cli.outputLines.last().text)
        assertEquals(CLIOutputType.SUCCESS, cli.outputLines.last().type)
    }

    @Test
    fun rebootNowSendsWithTwoSecondTimeout() = runTest {
        val sent = mutableListOf<Pair<String, Duration>>()
        val cli = session { command, timeout ->
            sent += command to timeout
            ""
        }
        cli.executeCommand("reboot now")
        assertEquals(listOf("reboot now" to 2.seconds), sent)
    }

    @Test
    fun rebootPrefixSendsWithTwoSecondTimeoutAndTreatsTimeoutAsSuccess() = runTest {
        val sent = mutableListOf<Pair<String, Duration>>()
        val cli = session { command, timeout ->
            sent += command to timeout
            throw RemoteNodeError.Timeout
        }
        cli.executeCommand("rebootnow")
        assertEquals(listOf("rebootnow" to 2.seconds), sent)
        assertEquals("reboot sent", cli.outputLines.last().text)
        assertEquals(CLIOutputType.SUCCESS, cli.outputLines.last().type)
    }

    @Test
    fun nonMatchingRebootSpellingsSendWithDefaultTimeoutAndResponse() = runTest {
        for (command in listOf("rebot", "REBOOT")) {
            val sent = mutableListOf<Pair<String, Duration>>()
            val cli = session { cmd, timeout ->
                sent += cmd to timeout
                "Unknown command"
            }
            cli.executeCommand(command)
            assertEquals(listOf(command to 10.seconds), sent)
            assertEquals("Unknown command", cli.outputLines.last().text)
            assertEquals(CLIOutputType.RESPONSE, cli.outputLines.last().type)
            assertFalse(cli.outputLines.any { it.type == CLIOutputType.SUCCESS })
        }
    }

    @Test
    fun cancelledRebootDoesNotAppendErrorOrSuccess() = runTest {
        val sent = mutableListOf<String>()
        val cli = session { command, _ ->
            sent += command
            throw CancellationException("cancelled")
        }
        assertFailsWith<CancellationException> {
            cli.executeCommand("reboot")
        }
        assertEquals(listOf("reboot"), sent)
        assertFalse(cli.outputLines.any { it.type == CLIOutputType.ERROR })
        assertFalse(cli.outputLines.any { it.type == CLIOutputType.SUCCESS })
    }

    @Test
    fun getAfSendsWithDefaultTimeoutAndAppendsResponse() = runTest {
        val sent = mutableListOf<Pair<String, Duration>>()
        val cli = session { command, timeout ->
            sent += command to timeout
            "af: 1"
        }
        cli.executeCommand("get af")
        assertEquals(listOf("get af" to 10.seconds), sent)
        assertEquals("af: 1", cli.outputLines.last().text)
        assertEquals(CLIOutputType.RESPONSE, cli.outputLines.last().type)
    }

    @Test
    fun permissionDeniedSetTxAppendsErrorLine() = runTest {
        val sent = mutableListOf<String>()
        val cli = session { command, _ ->
            sent += command
            throw RemoteNodeError.PermissionDenied
        }
        cli.executeCommand("set tx 22")
        assertEquals(listOf("set tx 22"), sent)
        assertEquals(CLIOutputType.ERROR, cli.outputLines.last().type)
    }

    @Test
    fun twoSessionsEachSendOnlyOnTheirOwnClosure() = runTest {
        val sentA = mutableListOf<String>()
        val sentB = mutableListOf<String>()
        val cliA = session { command, _ ->
            sentA += command
            ""
        }
        val cliB = session { command, _ ->
            sentB += command
            ""
        }
        cliA.executeCommand("ver")
        cliB.executeCommand("reboot")
        assertEquals(listOf("ver"), sentA)
        assertEquals(listOf("reboot"), sentB)
    }

    @Test
    fun helpResponseBlockContainsTheHeaderAndTheStatsLine() = runTest {
        val helpMessages = messages.copy(
            help = listOf(
                "Available commands:",
                "  clear stats\n    Reset node statistics",
            ),
        )
        val cli = NodeCliSession(
            sessionName = "NodeA",
            messages = { helpMessages },
            sendRawCommand = { _, _ -> "" },
        )
        cli.executeCommand("help")
        val helpLine = cli.outputLines.first { it.text.contains("Available commands") }
        val block = cli.getResponseBlock(helpLine)
        assertTrue(block.contains("Available commands"))
        assertTrue(block.contains("Reset node statistics"))
    }

    @Test
    fun normalCommandAppendsResponse() = runTest {
        val cli = session { _, _ -> "device response" }
        cli.executeCommand("get name")
        assertEquals("device response", cli.outputLines.last().text)
        assertEquals(CLIOutputType.RESPONSE, cli.outputLines.last().type)
        assertFalse(cli.isWaitingForResponse)
    }

    @Test
    fun rebootTreatsSuccessAndTimeoutAsSent() = runTest {
        val success = session { _, _ -> "" }
        success.executeCommand("reboot")
        assertEquals("reboot sent", success.outputLines.last().text)
        assertEquals(CLIOutputType.SUCCESS, success.outputLines.last().type)

        val timedOut = session { _, _ -> throw RemoteNodeError.Timeout }
        timedOut.executeCommand("reboot now")
        assertEquals("reboot sent", timedOut.outputLines.last().text)
        assertEquals(CLIOutputType.SUCCESS, timedOut.outputLines.last().type)
    }

    @Test
    fun commandErrorAppendsErrorLine() = runTest {
        val cli = session { _, _ -> throw RemoteNodeError.SessionNotFound }
        cli.executeCommand("get name")
        assertEquals(CLIOutputType.ERROR, cli.outputLines.last().type)
    }

    @Test
    fun outputBufferIsCappedDroppingOldest() {
        val cli = session()
        repeat(1100) { cli.appendOutput("line $it", CLIOutputType.RESPONSE) }
        assertEquals(1000, cli.outputLines.size)
        assertEquals("line 1099", cli.outputLines.last().text)
    }

    @Test
    fun historyIsCappedAndNavigable() = runTest {
        val cli = session()
        repeat(105) { cli.executeCommand("cmd$it") }
        assertEquals(100, cli.commandHistory.size)
        assertEquals("cmd104", cli.commandHistory.last())
        assertEquals("cmd5", cli.commandHistory.first())

        cli.historyUp()
        assertEquals("cmd104", cli.currentInput)
        cli.historyUp()
        assertEquals("cmd103", cli.currentInput)
        cli.historyDown()
        assertEquals("cmd104", cli.currentInput)
        cli.historyDown()
        assertEquals("", cli.currentInput)
    }

    @Test
    fun cancelAppendsCancelledWhenWaiting() {
        val cli = session()
        cli.cancelCurrentCommand()
        assertFalse(cli.outputLines.any { it.text == "cancelled" })
    }

    @Test
    fun ghostTextCompletesTheCommandWord() {
        val cli = session()
        cli.currentInput = "he"
        cli.updateGhostText(cursorAtEnd = true)
        assertEquals("lp", cli.ghostText)
        cli.acceptGhostText()
        assertEquals("help", cli.currentInput)
    }

    @Test
    fun tabAppliesSingleCompletionAndCyclesMultiple() {
        val single = session()
        single.currentInput = "hel"
        assertEquals(null, single.tabComplete())
        assertEquals("help ", single.currentInput)

        val multi = session()
        multi.currentInput = "cl"
        val suggestions = multi.tabComplete()
        assertNotNull(suggestions)
        assertTrue(suggestions.size > 1)
        multi.tabComplete()
        assertEquals(0, multi.tabSelectionIndex)
        assertTrue(multi.applySuggestionAt(1))
        assertEquals("${suggestions[1]} ", multi.currentInput)
        assertEquals(null, multi.tabSuggestions)
    }

    @Test
    fun remoteTargetFiltersTabCompletionsByNodeRole() {
        val repeaterCli = NodeCliSession(
            sessionName = "Rep",
            messages = { messages },
            remoteTarget = CliRemoteTarget.REPEATER,
            sendRawCommand = { _, _ -> "" },
        )
        repeaterCli.currentInput = "room"
        assertEquals(null, repeaterCli.tabComplete())
        assertEquals("room", repeaterCli.currentInput)

        val roomCli = NodeCliSession(
            sessionName = "Room",
            messages = { messages },
            remoteTarget = CliRemoteTarget.ROOM,
            sendRawCommand = { _, _ -> "" },
        )
        roomCli.currentInput = "disc"
        assertEquals(null, roomCli.tabComplete())
        assertEquals("disc", roomCli.currentInput)

        val sensorCli = NodeCliSession(
            sessionName = "Sens",
            messages = { messages },
            remoteTarget = CliRemoteTarget.SENSOR,
            sendRawCommand = { _, _ -> "" },
        )
        sensorCli.currentInput = "disc"
        assertEquals(null, sensorCli.tabComplete())
        assertEquals("disc", sensorCli.currentInput)
    }
}
