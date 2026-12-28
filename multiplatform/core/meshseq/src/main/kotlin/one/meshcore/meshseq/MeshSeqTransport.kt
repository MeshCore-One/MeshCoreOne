package one.meshcore.meshseq

import uniffi.mc1_ffi.meshSeqDataField

object MeshSeqTransport {
    const val APPLICATION_DATA_TYPE: Int = 0x0180
    const val FORMAT_BYTE: Int = MeshSeqCodec.FORMAT_BYTE

    fun dataField(text: String, senderName: String, sendTime: Long): ByteArray {
        if (!text.contains(MeshSeqCodec.TEXT_PREFIX)) throw MeshSeqCodecException.Damaged
        return meshSeqDataField(text, senderName, sendTime.toUInt()) ?: throw MeshSeqCodecException.Damaged
    }
}
