package one.meshcore.map

import one.meshcore.map.OfflinePackLifecycleGate.CallbackAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfflinePackLifecycleGateTest {
    @Test
    fun asyncCallbackCannotResurrectPausedOrDeletedPack() {
        val gate = OfflinePackLifecycleGate()

        val deletedToken = gate.beginActive("pack-deleted")
        assertEquals(CallbackAction.ACTIVATE, gate.resolveActivation("pack-deleted", deletedToken))
        gate.markDeleted("pack-deleted")
        assertEquals(CallbackAction.DELETE, gate.resolveActivation("pack-deleted", deletedToken))
        assertFalse(gate.allowsActiveUpdate("pack-deleted", deletedToken))
        assertFalse(gate.allowsProgressUpdate("pack-deleted"))

        val pausedToken = gate.beginActive("pack-paused")
        gate.markPaused("pack-paused")
        assertEquals(CallbackAction.KEEP_PAUSED, gate.resolveActivation("pack-paused", pausedToken))
        assertFalse(gate.allowsActiveUpdate("pack-paused", pausedToken))
        assertTrue(gate.allowsProgressUpdate("pack-paused"))
    }

    @Test
    fun supersededActivationAndPauseCallbacksAreIgnoredAfterRestart() {
        val gate = OfflinePackLifecycleGate()

        val oldStart = gate.beginActive("pack-1")
        val oldPause = gate.markPaused("pack-1")
        val restarted = gate.beginActive("pack-1")

        assertEquals(CallbackAction.IGNORE, gate.resolveActivation("pack-1", oldStart))
        assertEquals(CallbackAction.IGNORE, gate.resolveActivation("pack-1", oldPause))
        assertFalse(gate.allowsActiveUpdate("pack-1", oldStart))
        assertEquals(CallbackAction.ACTIVATE, gate.resolveActivation("pack-1", restarted))
        assertTrue(gate.allowsActiveUpdate("pack-1", restarted))
    }
}
