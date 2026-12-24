package one.meshcore.backup

import one.meshcore.model.Uuid
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupDtoRedactionTest {
    @Test
    fun channelDtoToStringRedactsSecret() {
        val secret = ByteArray(SECRET_SIZE) { (0x40 + it).toByte() }
        val dto = ChannelDto(
            id = Uuid.normalized("C0000000-0000-0000-0000-000000000001"),
            radioID = Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
            index = 1,
            name = "Ops",
            secret = secret,
            isEnabled = true,
            unreadCount = 0,
        )
        val rendered = dto.toString()
        assertTrue(rendered.contains("[REDACTED]"))
        assertFalse(rendered.contains(secret.contentToString()))
        assertFalse(rendered.contains("40414243", ignoreCase = true))
    }

    private companion object {
        const val SECRET_SIZE = 16
    }
}
