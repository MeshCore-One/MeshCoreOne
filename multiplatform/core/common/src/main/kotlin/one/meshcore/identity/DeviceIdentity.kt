package one.meshcore.identity

import one.meshcore.model.Uuid
import one.meshcore.rustffi.PublicKey
import uniffi.mc1_ffi.deriveDeviceUuid

// Derives Device.id from the first 16 bytes of SHA-256(publicKey) verbatim (no version bits).
// Distinct from radioID, which is minted once per identity and resolved by public key.
object DeviceIdentity {
    fun deriveUuid(publicKey: ByteArray): Uuid =
        Uuid.fromBytes(deriveDeviceUuid(PublicKey.fromBytes(publicKey)).toBytes())
}
