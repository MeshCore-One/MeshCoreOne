package one.meshcore.meshseq

import androidx.compose.runtime.Immutable
import one.meshcore.chat.ChatConstants
import uniffi.mc1_ffi.cleanMeshSeqName
import uniffi.mc1_ffi.decodeChannelAppDataEnvelope
import uniffi.mc1_ffi.encodeBase91
import uniffi.mc1_ffi.encodeChannelAppDataEnvelope
import uniffi.mc1_ffi.meshSeqDataField

object MeshSeqTransport {
    const val APPLICATION_DATA_TYPE: Int = 0x0180
    const val FORMAT_BYTE: Int = MeshSeqCodec.FORMAT_BYTE
    const val SEND_TIME_BYTE_COUNT = 4
    const val MAXIMUM_SENDER_NAME_BYTES = 64

    private const val FORMAT_FAMILY_MASK = 0xF0
    private const val FORMAT_FAMILY = 0x40
    private const val REVISION_MASK = 0x0F
    private const val REVISION_SHIFT = 4
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8

    @Immutable
    data class DecodedDatagram(val senderName: String, val text: String, val sendTime: Long)

    fun encode(text: String, senderName: String, sendTime: Long): ByteArray {
        val raw = MeshSeqCodec.validatedRawPayload(fromText = text)
        return encode(rawPayload = raw, senderName = senderName, sendTime = sendTime)
    }

    fun encode(rawPayload: ByteArray, senderName: String, sendTime: Long): ByteArray {
        if (rawPayload.isEmpty()) throw MeshSeqCodecException.Damaged
        val name = cleanMeshSeqName(senderName)
        return encodeChannelAppDataEnvelope(
            appPayload = applicationPayload(body = rawPayload, sendTime = sendTime),
            senderName = name,
        )
    }

    fun dataField(text: String, senderName: String, sendTime: Long): ByteArray {
        if (!text.contains(MeshSeqCodec.TEXT_PREFIX)) throw MeshSeqCodecException.Damaged
        return meshSeqDataField(text, senderName, sendTime.toUInt()) ?: throw MeshSeqCodecException.Damaged
    }

    fun decode(dataType: Int, data: ByteArray): DecodedDatagram? {
        if (dataType != APPLICATION_DATA_TYPE ||
            data.size > ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES
        ) {
            return null
        }
        val unwrapped = decodeChannelAppDataEnvelope(data) ?: return null
        if (unwrapped.senderName.encodeToByteArray().size > MAXIMUM_SENDER_NAME_BYTES) return null
        val parsed = parseAppPayload(unwrapped.appPayload) ?: return null
        try {
            MeshSeqV4Decoder.decode(
                payload = parsed.second,
                maxTotalExpandedEvents = MeshSeqV4Decoder.DEFAULT_SYNCHRONOUS_EVENT_CAP,
            )
        } catch (_: MeshSeqCodecException) {
            return null
        } catch (_: MeshSeqV4Decoder.ExceededTotalEventCapException) {
            return null
        }
        return DecodedDatagram(
            senderName = unwrapped.senderName,
            text = MeshSeqCodec.TEXT_PREFIX + encodeBase91(parsed.second),
            sendTime = parsed.first,
        )
    }

    fun applicationPayload(body: ByteArray, sendTime: Long): ByteArray {
        val payload = ByteArray(1 + SEND_TIME_BYTE_COUNT + body.size)
        payload[0] = FORMAT_BYTE.toByte()
        for (i in 0 until SEND_TIME_BYTE_COUNT) {
            payload[1 + i] = ((sendTime ushr (BITS_PER_BYTE * i)) and BYTE_MASK.toLong()).toByte()
        }
        body.copyInto(payload, destinationOffset = 1 + SEND_TIME_BYTE_COUNT)
        return payload
    }

    private fun parseAppPayload(appPayload: ByteArray): Pair<Long, ByteArray>? {
        if (appPayload.size <= 1 + SEND_TIME_BYTE_COUNT) return null
        val format = appPayload[0].toInt() and BYTE_MASK
        if ((format and FORMAT_FAMILY_MASK) != FORMAT_FAMILY) return null
        val body = appPayload.copyOfRange(1 + SEND_TIME_BYTE_COUNT, appPayload.size)
        val revision = body[0].toInt() and BYTE_MASK
        if ((format and REVISION_MASK) != (revision ushr REVISION_SHIFT)) return null
        var sendTime = 0L
        for (i in 0 until SEND_TIME_BYTE_COUNT) {
            sendTime = sendTime or ((appPayload[1 + i].toLong() and BYTE_MASK.toLong()) shl (BITS_PER_BYTE * i))
        }
        return sendTime to body
    }
}
