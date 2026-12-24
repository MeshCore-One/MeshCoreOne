package one.meshcore.tools

interface SessionToolWorkspace {
    fun expireDeadline()

    fun reset(isCurrentOwner: () -> Boolean)

    fun reattach(isCurrentOwner: () -> Boolean)

    fun pauseDiscoveryPolls() {}
}

private const val BYTE_MASK = 0xFF
private const val SHIFT_8 = 8
private const val SHIFT_16 = 16
private const val SHIFT_24 = 24

fun tagToLittleEndianBytes(tag: Long): ByteArray {
    val u = tag.toInt()
    return byteArrayOf(
        (u and BYTE_MASK).toByte(),
        ((u ushr SHIFT_8) and BYTE_MASK).toByte(),
        ((u ushr SHIFT_16) and BYTE_MASK).toByte(),
        ((u ushr SHIFT_24) and BYTE_MASK).toByte(),
    )
}
