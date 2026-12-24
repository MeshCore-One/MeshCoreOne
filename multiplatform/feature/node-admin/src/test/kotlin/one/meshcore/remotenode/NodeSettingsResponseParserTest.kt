package one.meshcore.remotenode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeSettingsResponseParserTest {
    @Test
    fun clockResponseTextExtractsTheUtcShape() {
        assertEquals(
            "06:40 - 18/4/2025 UTC",
            NodeSettingsResponseParser.clockResponseText("06:40 - 18/4/2025 UTC"),
        )
        assertEquals(
            "15:35 - 14/8/2026 UTC",
            NodeSettingsResponseParser.clockResponseText("OK - clock set: 15:35 - 14/8/2026 UTC"),
        )
        assertNull(NodeSettingsResponseParser.clockResponseText("OK - clock set"))
        assertNull(NodeSettingsResponseParser.clockResponseText("Alpha Repeater"))
    }

    @Test
    fun utcEpochSecondsParsesClockResponse() {
        assertEquals(1_744_958_400L, NodeSettingsResponseParser.utcEpochSeconds("06:40 - 18/4/2025 UTC"))
        assertNull(NodeSettingsResponseParser.utcEpochSeconds("no clock here"))
    }

    @Test
    fun clockDriftSecondsIsNodeMinusNow() {
        val node = 1_744_958_400L
        assertEquals(300.0, NodeSettingsResponseParser.clockDriftSeconds("06:40 - 18/4/2025 UTC", node - 300))
        assertEquals(-60.0, NodeSettingsResponseParser.clockDriftSeconds("06:40 - 18/4/2025 UTC", node + 60))
        assertNull(NodeSettingsResponseParser.clockDriftSeconds("no clock here", node))
    }

    @Test
    fun classifyClockSync() {
        assertIs<NodeSettingsResponseParser.ClockSyncOutcome.Synced>(
            NodeSettingsResponseParser.classifyClockSyncResponse("OK"),
        )
        assertIs<NodeSettingsResponseParser.ClockSyncOutcome.Synced>(
            NodeSettingsResponseParser.classifyClockSyncResponse("OK - clock set"),
        )
        assertIs<NodeSettingsResponseParser.ClockSyncOutcome.Synced>(
            NodeSettingsResponseParser.classifyClockSyncResponse("ok"),
        )
        assertIs<NodeSettingsResponseParser.ClockSyncOutcome.ClockAhead>(
            NodeSettingsResponseParser.classifyClockSyncResponse("ERR: clock cannot go backwards"),
        )
        assertIs<NodeSettingsResponseParser.ClockSyncOutcome.ClockAhead>(
            NodeSettingsResponseParser.classifyClockSyncResponse("(ERR: clock cannot go backwards)"),
        )
        val failed = NodeSettingsResponseParser.classifyClockSyncResponse("ERR: some other problem")
        assertIs<NodeSettingsResponseParser.ClockSyncOutcome.Failed>(failed)
        assertEquals("some other problem", failed.message)
        assertIs<NodeSettingsResponseParser.ClockSyncOutcome.Unexpected>(
            NodeSettingsResponseParser.classifyClockSyncResponse("915.0,250.0,10,5"),
        )
    }

    @Test
    fun passwordChangeSuccessClassification() {
        assertTrue(NodeSettingsResponseParser.isPasswordChangeSuccessful("OK"))
        assertTrue(NodeSettingsResponseParser.isPasswordChangeSuccessful("password now: hunter2"))
        assertTrue(NodeSettingsResponseParser.isPasswordChangeSuccessful("password now: a/b:c"))
        assertTrue(!NodeSettingsResponseParser.isPasswordChangeSuccessful("ERR: nope"))
    }

    @Test
    fun ownerInfoWireAndDisplayMapping() {
        assertEquals("line1\nline2", NodeSettingsResponseParser.displayOwnerInfo("line1|line2"))
        assertEquals("line1|line2", NodeSettingsResponseParser.wireOwnerInfo("line1\nline2"))
    }
}
