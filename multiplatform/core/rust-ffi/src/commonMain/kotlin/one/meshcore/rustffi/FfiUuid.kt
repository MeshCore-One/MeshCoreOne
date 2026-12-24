package one.meshcore.rustffi

import one.meshcore.model.Uuid
import kotlin.uuid.ExperimentalUuidApi

private const val UUID_BYTE_LENGTH = 16

@OptIn(ExperimentalUuidApi::class)
fun Uuid.toFfiBytes(): ByteArray = kotlin.uuid.Uuid.parse(value).toByteArray()

fun ByteArray.toMc1Uuid(): Uuid {
    require(size == UUID_BYTE_LENGTH) { "Expected $UUID_BYTE_LENGTH-byte UUID, got $size" }
    return Uuid.fromBytes(this)
}
