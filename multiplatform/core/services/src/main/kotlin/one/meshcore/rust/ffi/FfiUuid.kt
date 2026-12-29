package one.meshcore.rust.ffi

import one.meshcore.connection.BleMac
import one.meshcore.model.Uuid
import one.meshcore.rustffi.BleMacBytes
import one.meshcore.rustffi.ChannelId
import one.meshcore.rustffi.ChannelSecret16
import one.meshcore.rustffi.ContactId
import one.meshcore.rustffi.PublicKey
import one.meshcore.rustffi.RadioId
import one.meshcore.rustffi.Seed32
import kotlin.uuid.ExperimentalUuidApi

private const val UUID_BYTE_LENGTH = 16

@OptIn(ExperimentalUuidApi::class)
fun Uuid.toFfiBytes(): ByteArray = kotlin.uuid.Uuid.parse(value).toByteArray()

fun ByteArray.toMc1Uuid(): Uuid {
    require(size == UUID_BYTE_LENGTH) { "Expected $UUID_BYTE_LENGTH-byte UUID, got $size" }
    return Uuid.fromBytes(this)
}

fun Uuid.toFfiRadioId(): RadioId = RadioId.fromString(value)

fun RadioId.toMc1Uuid(): Uuid = Uuid.normalized(toString())

fun Uuid.toFfiChannelId(): ChannelId = ChannelId.fromString(value)

fun ChannelId.toMc1Uuid(): Uuid = Uuid.normalized(toString())

fun Uuid.toFfiContactId(): ContactId = ContactId.fromString(value)

fun ContactId.toMc1Uuid(): Uuid = Uuid.normalized(toString())

fun ByteArray.toFfiPublicKey(): PublicKey = PublicKey.fromBytes(this)

fun ByteArray.toFfiChannelSecret16(): ChannelSecret16 = ChannelSecret16.fromBytes(this)

fun ByteArray.toFfiSeed32(): Seed32 = Seed32.fromBytes(this)

fun BleMac.toFfiBleMacBytes(): BleMacBytes = BleMacBytes.fromBytes(toBytes())

fun BleMacBytes.toDomainBleMac(): BleMac = BleMac.fromBytes(toBytes())
