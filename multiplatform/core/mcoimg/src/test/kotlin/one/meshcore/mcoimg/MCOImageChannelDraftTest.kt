package one.meshcore.mcoimg

import one.meshcore.chat.ChatConstants
import uniffi.mc1_ffi.encodeBase91
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MCOImageChannelDraftTest {
    private val sampleIm3 = "im3:g/5WjAL`NA"

    private fun sampleIm4(): String {
        val raster = (MCOImageCodec.content(sampleIm3) as MCOImageContent.Raster).image
        return MCOImageCodec.encodeRaster(
            image = raster,
            transport = MCOImageRasterTransport.CHANNEL_DATA,
            nonce = 0,
        ).text
    }

    @Test
    fun nonMcoImageReturnsNull() {
        assertNull(MCOImageChannelDraft.evaluate("hello world", senderNameByteCount = 5, supportsChannelData = true))
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertNull(MCOImageChannelDraft.evaluate(ringtone, senderNameByteCount = 5, supportsChannelData = true))
    }

    @Test
    fun im3EvaluatesGroupTextOnLegacyFirmwareAndDatagramOnChannelDataFirmware() {
        val legacy = assertIs<MCOImageChannelDraft.GroupText>(
            MCOImageChannelDraft.evaluate(sampleIm3, senderNameByteCount = 5, supportsChannelData = false),
        )
        assertTrue(legacy.isSendable)
        assertFalse(legacy.isOverLimit)
        assertIs<MCOImageContent.Raster>(legacy.content)
        assertEquals(ChatConstants.maxChannelMessageLength(5), legacy.maxBytes)

        val datagram = assertIs<MCOImageChannelDraft.Datagram>(
            MCOImageChannelDraft.evaluate(sampleIm3, senderNameByteCount = 5, supportsChannelData = true),
        )
        assertTrue(datagram.isSendable)
        assertFalse(datagram.isOverLimit)
        assertEquals(ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES, datagram.maxBytes)
    }

    @Test
    fun im4RequiresChannelDataFirmwareWhenUnsupportedAndEvaluatesBudgetWhenSupported() {
        val im4 = sampleIm4()
        val gated = assertIs<MCOImageChannelDraft.RequiresChannelDataFirmware>(
            MCOImageChannelDraft.evaluate(im4, senderNameByteCount = 5, supportsChannelData = false),
        )
        assertFalse(gated.isSendable)
        assertIs<MCOImageContent.Document>(gated.content)

        val allowed = assertIs<MCOImageChannelDraft.Datagram>(
            MCOImageChannelDraft.evaluate(im4, senderNameByteCount = 5, supportsChannelData = true),
        )
        assertTrue(allowed.isSendable)
        assertFalse(allowed.isOverLimit)

        val overDatagram = assertIs<MCOImageChannelDraft.Datagram>(
            MCOImageChannelDraft.evaluate(im4, senderNameByteCount = 160, supportsChannelData = true),
        )
        assertFalse(overDatagram.isSendable)
        assertTrue(overDatagram.isOverLimit)
        assertEquals(ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES, overDatagram.maxBytes)
    }

    @Test
    fun unsupportedIm5AndDamagedPayloadsAreRejected() {
        val v5Payload = byteArrayOf(0x15, 0x00, 0x00)
        val im5 = "im5:" + encodeBase91(v5Payload)
        val unsupported = assertIs<MCOImageChannelDraft.Unsupported>(
            MCOImageChannelDraft.evaluate(im5, senderNameByteCount = 5, supportsChannelData = true),
        )
        assertFalse(unsupported.isSendable)
        assertFalse(unsupported.isOverLimit)

        val damaged = assertIs<MCOImageChannelDraft.Damaged>(
            MCOImageChannelDraft.evaluate("im3:!!!!", senderNameByteCount = 5, supportsChannelData = true),
        )
        assertFalse(damaged.isSendable)
        assertNull(damaged.previewContent)
    }

    @Test
    fun oversizedBodyAndLongSenderNameExceedChannelBudgets() {
        val clampedGroup = assertIs<MCOImageChannelDraft.GroupText>(
            MCOImageChannelDraft.evaluate(sampleIm3, senderNameByteCount = 150, supportsChannelData = false),
        )
        assertEquals(106, clampedGroup.maxBytes)
        assertTrue(clampedGroup.isSendable)
        assertFalse(clampedGroup.isOverLimit)

        val oversizedBody = "im3:" + "A".repeat(250)
        val oversizedLegacy = assertIs<MCOImageChannelDraft.Oversized>(
            MCOImageChannelDraft.evaluate(oversizedBody, senderNameByteCount = 5, supportsChannelData = false),
        )
        assertFalse(oversizedLegacy.isSendable)
        assertTrue(oversizedLegacy.isOverLimit)

        val oversizedV4Body = "im4:" + "A".repeat(250)
        assertIs<MCOImageChannelDraft.RequiresChannelDataFirmware>(
            MCOImageChannelDraft.evaluate(oversizedV4Body, senderNameByteCount = 5, supportsChannelData = false),
        )
        val oversizedV4Supported = assertIs<MCOImageChannelDraft.Oversized>(
            MCOImageChannelDraft.evaluate(oversizedV4Body, senderNameByteCount = 5, supportsChannelData = true),
        )
        assertFalse(oversizedV4Supported.isSendable)
        assertEquals(ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES, oversizedV4Supported.maxBytes)
    }
}
