package one.meshcore.transport

import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiStreamFramer
import uniffi.mc1_ffi.encodeOutboundFrame
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WiFiFrameCodecTest {
    @Test
    fun encodeAndStreamFramerRoundTripOverFfi() {
        val payload = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val encoded = encodeOutboundFrame(payload)
        assertContentEquals(byteArrayOf(0x3C, 0x04, 0x00, 0x10, 0x20, 0x30, 0x40), encoded)
        assertFailsWith<FfiException.InvalidArgument> { encodeOutboundFrame(ByteArray(0)) }
        val tooLarge = assertFailsWith<FfiException.FrameTooLarge> { encodeOutboundFrame(ByteArray(177)) }
        assertEquals(177u, tooLarge.actual)
        assertEquals(176u, tooLarge.max)

        val inbound = encoded.copyOf().also { it[0] = 0x3E }
        FfiStreamFramer().use { framer ->
            assertTrue(framer.decodeChunk(inbound.copyOfRange(0, 4)).isEmpty())
            val frames = framer.decodeChunk(inbound.copyOfRange(4, inbound.size))
            assertEquals(1, frames.size)
            assertContentEquals(payload, frames[0])
        }
    }
}
