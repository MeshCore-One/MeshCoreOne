package one.meshcore.identity

import one.meshcore.crypto.sha256
import one.meshcore.model.Uuid

// Derives Device.id from the first 16 bytes of SHA-256(publicKey) verbatim (no version bits).
// Distinct from radioID, which is minted once per identity and resolved by public key.
object DeviceIdentity {
    fun deriveUuid(publicKey: ByteArray): Uuid = Uuid.fromBytes(sha256(publicKey).copyOfRange(0, UUID_BYTES))

    private const val UUID_BYTES = 16
}
