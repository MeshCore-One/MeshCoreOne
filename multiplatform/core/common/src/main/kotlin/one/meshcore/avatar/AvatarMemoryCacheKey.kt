package one.meshcore.avatar

import androidx.compose.runtime.Immutable
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex

private const val FNV_OFFSET_BASIS = -3750763034362895579L
private const val FNV_PRIME = 1099511628211L
private const val BYTE_MASK_LONG = 0xFFL
private const val HEX_RADIX = 16
private const val RUST_AVATAR_KEY_PREFIX = "rust-avatar:"

@Immutable
data class ContactAvatarKey(val contactId: Uuid, val avatarHash: String, val publicKeyHex: String? = null)

fun avatarMemoryCacheKey(bytes: ByteArray): String {
    var hash = FNV_OFFSET_BASIS
    for (byte in bytes) {
        hash = hash xor (byte.toLong() and BYTE_MASK_LONG)
        hash *= FNV_PRIME
    }
    return "avatar:${bytes.size}:${hash.toULong().toString(HEX_RADIX)}"
}

fun rustAvatarCacheKey(publicKey: ByteArray, avatarUpdatedAt: Double?): String =
    "$RUST_AVATAR_KEY_PREFIX${publicKey.toLowercaseHex()}:${avatarUpdatedAt?.toBits() ?: 0L}"

fun isRustAvatarCacheKey(key: String): Boolean = key.startsWith(RUST_AVATAR_KEY_PREFIX)
