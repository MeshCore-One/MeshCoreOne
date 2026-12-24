package one.meshcore.remotenode.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NodeAuthStateRedactionTest {
    @Test
    fun nodeAuthStateToStringRedactsPassword() {
        val secretPassword = "top-secret-repeater-pw"
        val state = NodeAuthState(password = secretPassword)

        val rendered = state.toString()
        assertTrue(rendered.contains("password=<redacted>"))
        assertFalse(rendered.contains(secretPassword))
    }
}
