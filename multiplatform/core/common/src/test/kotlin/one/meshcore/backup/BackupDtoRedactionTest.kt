package one.meshcore.backup

import one.meshcore.model.Uuid
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class BackupDtoRedactionTest {
    @Test
    fun channelDtoToStringRedactsSecret() {
        val secret = ByteArray(SECRET_SIZE) { (0x40 + it).toByte() }
        val dto = ChannelDto(
            id = Uuid.normalized("C0000000-0000-0000-0000-000000000001"),
            radioID = Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
            name = "Ops",
            secret = secret,
            isEnabled = true,
            unreadCount = 0,
            slotIndex = 1,
        )
        val rendered = dto.toString()
        assertTrue(rendered.contains("[REDACTED]"))
        assertFalse(rendered.contains(secret.contentToString()))
        assertFalse(rendered.contains("40414243", ignoreCase = true))
    }

    @Test
    fun messageContentBinaryVariantsUseDefensiveCopyAndValueEquality() {
        val imgInput = byteArrayOf(0x14, 0x00, 0x01, 0x02)
        val imgA = MessageContent.McoImageBytes(imgInput)
        val imgB = MessageContent.McoImageBytes(byteArrayOf(0x14, 0x00, 0x01, 0x02))
        imgInput[0] = 0x7F
        val imgCopy = imgA.bytes
        imgCopy[1] = 0x7F

        assertEquals(imgA, imgB)
        assertEquals(imgA.hashCode(), imgB.hashCode())
        assertContentEquals(byteArrayOf(0x14, 0x00, 0x01, 0x02), imgA.bytes)
        assertNotEquals(imgA, MessageContent.McoImageBytes(byteArrayOf(0x14, 0x00, 0x01, 0x03)))

        val seqInput = byteArrayOf(0x44, 0x50, 0x01)
        val seqA = MessageContent.MeshSeqBytes(seqInput)
        val seqB = MessageContent.MeshSeqBytes(byteArrayOf(0x44, 0x50, 0x01))
        seqInput[0] = 0x00
        val seqCopy = seqA.bytes
        seqCopy[2] = 0x00

        assertEquals(seqA, seqB)
        assertEquals(seqA.hashCode(), seqB.hashCode())
        assertContentEquals(byteArrayOf(0x44, 0x50, 0x01), seqA.bytes)
        assertNotEquals(seqA, MessageContent.MeshSeqBytes(byteArrayOf(0x44, 0x50, 0x02)))
    }

    private companion object {
        const val SECRET_SIZE = 16
    }
}
