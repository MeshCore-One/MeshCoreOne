use alloc::{string::String, vec::Vec};
use core::{fmt, ops::Deref, str};

use aes::{
    Aes128,
    cipher::{Array, BlockCipherDecrypt, KeyInit},
};
use curve25519_dalek::{
    edwards::{CompressedEdwardsY, EdwardsPoint},
    montgomery::MontgomeryPoint,
    scalar::Scalar,
};
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256, Sha512};
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

use crate::{PayloadType, TextType, types::define_error, wire::slice_to_nul};

pub const AES_BLOCK_LEN: usize = 16;
pub const MAC_LEN: usize = 2;

define_error! {
    CryptoError {
        InvalidKeyLength => "invalid key length",
        InvalidPrivateKey => "invalid or unclamped private key",
        InvalidPublicKey => "invalid public key encoding",
        SmallOrderPoint => "small-order Ed25519 point rejected",
        NonContributorySharedSecret => "non-contributory Curve25519 shared secret",
        PayloadTooShort => "payload too short",
        MacMismatch => "MAC mismatch",
        InvalidCiphertext => "invalid ciphertext or plaintext layout",
        InvalidUtf8 => "invalid UTF-8 plaintext",
    }
}

#[derive(Clone, PartialEq, Eq, Zeroize, ZeroizeOnDrop)]
pub struct Secret<T: Zeroize>(T);

impl<T: Zeroize> Secret<T> {
    pub const fn new(value: T) -> Self {
        Self(value)
    }
}

impl<T: Zeroize> From<T> for Secret<T> {
    fn from(value: T) -> Self {
        Self(value)
    }
}

impl From<&str> for Secret<String> {
    fn from(value: &str) -> Self {
        Self(String::from(value))
    }
}

impl<T: Zeroize> Deref for Secret<T> {
    type Target = T;
    fn deref(&self) -> &T {
        &self.0
    }
}

impl<T: Zeroize> fmt::Debug for Secret<T> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("[REDACTED]")
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct X25519PublicKey(pub [u8; 32]);

impl X25519PublicKey {
    pub const fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }
}

#[derive(Debug)]
pub struct X25519SecretKey(Secret<[u8; 32]>);

impl X25519SecretKey {
    pub const fn from_bytes(bytes: [u8; 32]) -> Self {
        Self(Secret::new(bytes))
    }
    pub fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }
}

#[derive(Debug)]
pub struct ExpandedPrivateKey(Secret<[u8; 64]>);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelSecret(Secret<[u8; 32]>, usize);

fn copy_array<const N: usize>(bytes: &[u8]) -> [u8; N] {
    let mut out = [0u8; N];
    out.copy_from_slice(&bytes[..N]);
    out
}

impl ExpandedPrivateKey {
    pub fn from_slice(bytes: &[u8]) -> Result<Self, CryptoError> {
        let raw: [u8; 64] = bytes
            .try_into()
            .map_err(|_| CryptoError::InvalidKeyLength)?;
        if (raw[0] & 0x07) != 0 || (raw[31] & 0xC0) != 0x40 {
            return Err(CryptoError::InvalidPrivateKey);
        }
        let mut scalar = Zeroizing::new([0u8; 32]);
        scalar.copy_from_slice(&raw[..32]);
        let pk = EdwardsPoint::mul_base_clamped(*scalar)
            .compress()
            .to_bytes();
        if matches!(pk[0], 0x00 | 0xFF) {
            return Err(CryptoError::InvalidPrivateKey);
        }
        Ok(Self(Secret::new(raw)))
    }
    pub fn as_bytes(&self) -> &[u8; 64] {
        &self.0
    }
    pub fn public_key(&self) -> [u8; 32] {
        let mut scalar = Zeroizing::new([0u8; 32]);
        scalar.copy_from_slice(&self.0[..32]);
        EdwardsPoint::mul_base_clamped(*scalar)
            .compress()
            .to_bytes()
    }
    pub fn x25519_secret(&self) -> X25519SecretKey {
        X25519SecretKey(Secret::new(
            *self.0.first_chunk().expect("expanded key is 64 bytes"),
        ))
    }
}

impl ChannelSecret {
    pub fn from_16(bytes: [u8; 16]) -> Self {
        let mut buf = [0u8; 32];
        buf[..16].copy_from_slice(&bytes);
        Self(Secret::new(buf), 16)
    }
    pub fn from_slice(bytes: &[u8]) -> Result<Self, CryptoError> {
        let len = match bytes.len() {
            16 => 16,
            32 if bytes[16..].iter().all(|&b| b == 0) => 16,
            32 => 32,
            _ => return Err(CryptoError::InvalidKeyLength),
        };
        let mut buf = [0u8; 32];
        buf[..len].copy_from_slice(&bytes[..len]);
        Ok(Self(Secret::new(buf), len))
    }
    pub fn as_slice(&self) -> &[u8] {
        &self.0[..self.1]
    }
}

pub fn ed25519_public_to_x25519(pk: &[u8; 32]) -> Result<X25519PublicKey, CryptoError> {
    let p = CompressedEdwardsY(*pk)
        .decompress()
        .ok_or(CryptoError::InvalidPublicKey)?;
    if p.is_small_order() {
        return Err(CryptoError::SmallOrderPoint);
    }
    Ok(X25519PublicKey(p.to_montgomery().to_bytes()))
}

pub fn x25519_diffie_hellman(
    secret: &X25519SecretKey,
    their_public: &X25519PublicKey,
) -> Result<Secret<[u8; 32]>, CryptoError> {
    let s = Secret::new(MontgomeryPoint(their_public.0).mul_clamped(*secret.0).0);
    if s.iter().fold(0u8, |a, &b| a | b) == 0 {
        return Err(CryptoError::NonContributorySharedSecret);
    }
    Ok(s)
}

fn hmac_sha256(key: &[u8]) -> Hmac<Sha256> {
    Hmac::<Sha256>::new_from_slice(key).expect("HMAC accepts any key length")
}

fn mac_then_decrypt(key: &[u8], body: &[u8]) -> Result<Zeroizing<Vec<u8>>, CryptoError> {
    let (expected_mac, ct) = body
        .split_first_chunk::<MAC_LEN>()
        .filter(|(_, ct)| ct.len() >= AES_BLOCK_LEN)
        .ok_or(CryptoError::PayloadTooShort)?;
    if !ct.len().is_multiple_of(AES_BLOCK_LEN) {
        return Err(CryptoError::InvalidCiphertext);
    }
    let mut mac = hmac_sha256(key);
    mac.update(ct);
    mac.verify_truncated_left(expected_mac)
        .map_err(|_| CryptoError::MacMismatch)?;
    let aes_key = Zeroizing::new(copy_array::<AES_BLOCK_LEN>(key));
    let cipher = Aes128::new(&Array::from(*aes_key));
    let mut out = Zeroizing::new(ct.to_vec());
    for chunk in out.as_chunks_mut::<AES_BLOCK_LEN>().0 {
        cipher.decrypt_block(chunk.into());
    }
    Ok(out)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelPlaintext {
    pub timestamp_secs: u32,
    pub text: String,
}

pub fn channel_hash_bytes(secret: &[u8]) -> u8 {
    let input = if secret.len() == 32 && secret[16..].iter().all(|&b| b == 0) {
        &secret[..16]
    } else {
        secret
    };
    Sha256::digest(input)[0]
}

pub fn hashtag_channel_secret(name: &str) -> [u8; 16] {
    let mut h = Sha256::new();
    if !name.starts_with('#') {
        h.update(b"#");
    }
    h.update(name.as_bytes());
    copy_array(&h.finalize())
}

pub fn decrypt_channel_plaintext(
    payload: &[u8],
    secret: &ChannelSecret,
) -> Result<Vec<u8>, CryptoError> {
    let mut pt = mac_then_decrypt(secret.as_slice(), payload)?;
    Ok(core::mem::take(&mut *pt))
}

pub fn decrypt_channel(
    payload: &[u8],
    secret: &ChannelSecret,
) -> Result<ChannelPlaintext, CryptoError> {
    let pt = mac_then_decrypt(secret.as_slice(), payload)?;
    if (pt[4] >> 2) != TextType::PlainText.as_byte() {
        return Err(CryptoError::InvalidCiphertext);
    }
    let text = str::from_utf8(slice_to_nul(&pt[5..])).map_err(|_| CryptoError::InvalidUtf8)?;
    Ok(ChannelPlaintext {
        timestamp_secs: u32::from_le_bytes(copy_array(&pt)),
        text: String::from(text),
    })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DmPlaintext {
    pub timestamp_secs: u32,
    pub text_type: TextType,
    pub sender_prefix: Option<[u8; 4]>,
    pub text: String,
}

pub fn decrypt_dm_with_shared(
    payload: &[u8],
    shared_secret: &[u8; 32],
) -> Result<DmPlaintext, CryptoError> {
    let body = payload.get(2..).ok_or(CryptoError::PayloadTooShort)?;
    let pt = mac_then_decrypt(shared_secret, body)?;
    let text_type = TextType::from_byte(pt[4] >> 2).ok_or(CryptoError::InvalidCiphertext)?;
    let (sender_prefix, text_slice) = match text_type {
        TextType::Signed => (Some(copy_array::<4>(&pt[5..9])), &pt[9..]),
        TextType::PlainText | TextType::CliData | TextType::CliCommand => (None, &pt[5..]),
    };
    let text = str::from_utf8(slice_to_nul(text_slice)).map_err(|_| CryptoError::InvalidUtf8)?;
    Ok(DmPlaintext {
        timestamp_secs: u32::from_le_bytes(copy_array(&pt)),
        text_type,
        sender_prefix,
        text: String::from(text),
    })
}

pub fn decrypt_dm(
    payload: &[u8],
    my_secret: &X25519SecretKey,
    sender_x25519: &X25519PublicKey,
) -> Result<DmPlaintext, CryptoError> {
    let shared = x25519_diffie_hellman(my_secret, sender_x25519)?;
    decrypt_dm_with_shared(payload, &shared)
}

const ADVERT_PUBKEY_LEN: usize = 32;
const ADVERT_TIMESTAMP_LEN: usize = 4;
const ADVERT_SIGNATURE_LEN: usize = 64;
const ADVERT_HEADER_LEN: usize = ADVERT_PUBKEY_LEN + ADVERT_TIMESTAMP_LEN + ADVERT_SIGNATURE_LEN;
const MAX_ADVERT_DATA_SIZE: usize = 32;

fn verify_ed25519_parts(public_key: &[u8; 32], parts: &[&[u8]], signature: &[u8; 64]) -> bool {
    let Some(a_point) = CompressedEdwardsY(*public_key).decompress() else {
        return false;
    };
    if a_point.is_small_order() {
        return false;
    }
    let r_bytes = copy_array::<32>(&signature[..32]);
    let s_bytes = copy_array::<32>(&signature[32..]);
    let Some(r_point) = CompressedEdwardsY(r_bytes).decompress() else {
        return false;
    };
    let Some(s) = Option::<Scalar>::from(Scalar::from_canonical_bytes(s_bytes)) else {
        return false;
    };
    let mut h = Sha512::new();
    h.update(r_bytes);
    h.update(public_key);
    for part in parts {
        h.update(part);
    }
    let digest: [u8; 64] = h.finalize().into();
    let k = Scalar::from_bytes_mod_order_wide(&digest);
    EdwardsPoint::mul_base(&s) == r_point + a_point * k
}

pub fn verify_ed25519(public_key: &[u8; 32], message: &[u8], signature: &[u8; 64]) -> bool {
    verify_ed25519_parts(public_key, &[message], signature)
}

pub fn verify_advert_signature(packet_payload: &[u8]) -> Option<(&[u8; 32], u32)> {
    if packet_payload.len() < ADVERT_HEADER_LEN {
        return None;
    }
    let pubkey: &[u8; 32] = packet_payload[..ADVERT_PUBKEY_LEN].try_into().ok()?;
    let ts_bytes = &packet_payload[ADVERT_PUBKEY_LEN..ADVERT_PUBKEY_LEN + ADVERT_TIMESTAMP_LEN];
    let sig: &[u8; 64] = packet_payload
        [ADVERT_PUBKEY_LEN + ADVERT_TIMESTAMP_LEN..ADVERT_HEADER_LEN]
        .try_into()
        .ok()?;
    let app_data = &packet_payload[ADVERT_HEADER_LEN..];
    let clamped_app_data = &app_data[..app_data.len().min(MAX_ADVERT_DATA_SIZE)];
    if !verify_ed25519_parts(pubkey, &[pubkey, ts_bytes, clamped_app_data], sig) {
        return None;
    }
    Some((pubkey, u32::from_le_bytes(copy_array(ts_bytes))))
}

pub fn calculate_packet_hash(
    payload_type_bits: u8,
    path_len: u8,
    packet_payload: &[u8],
) -> [u8; 8] {
    let t = payload_type_bits & 0x0F;
    let mut h = Sha256::new();
    h.update([t]);
    if t == PayloadType::Trace.as_byte() {
        h.update(u16::from(path_len).to_le_bytes());
    }
    h.update(packet_payload);
    copy_array(&h.finalize())
}

pub fn derive_scope_key(region_name: &str) -> Option<[u8; 16]> {
    let t = region_name.trim();
    (!t.is_empty() && t != "*" && !t.starts_with('$')).then(|| hashtag_channel_secret(t))
}

pub fn calc_transport_code(scope_key: &[u8; 16], payload_type_bits: u8, payload: &[u8]) -> u16 {
    let mut mac = hmac_sha256(scope_key);
    mac.update(&[payload_type_bits & 0x0F]);
    mac.update(payload);
    let b = mac.finalize().into_bytes();
    match u16::from_le_bytes([b[0], b[1]]) {
        0 => 1,
        0xFFFF => 0xFFFE,
        raw => raw,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn find_clamped_key_with_pub_prefix(target_prefix: u8) -> ([u8; 64], [u8; 32]) {
        for counter in 0u32..100_000 {
            let digest = Sha512::digest(counter.to_le_bytes());
            let mut raw = [0u8; 64];
            raw.copy_from_slice(&digest);
            raw[0] &= 0xF8;
            raw[31] = (raw[31] & 0x3F) | 0x40;
            let mut scalar = [0u8; 32];
            scalar.copy_from_slice(&raw[..32]);
            let pk = EdwardsPoint::mul_base_clamped(scalar).compress().to_bytes();
            if pk[0] == target_prefix {
                return (raw, pk);
            }
        }
        panic!("failed to find clamped key with derived pubkey prefix {target_prefix:#04x}");
    }

    #[test]
    fn expanded_private_key_rejects_reserved_00_and_ff_derived_pubkey_prefixes() {
        let (raw_00, pk_00) = find_clamped_key_with_pub_prefix(0x00);
        assert_eq!(pk_00[0], 0x00);
        assert_eq!(raw_00[0] & 0x07, 0);
        assert_eq!(raw_00[31] & 0xC0, 0x40);
        assert_eq!(
            ExpandedPrivateKey::from_slice(&raw_00).unwrap_err(),
            CryptoError::InvalidPrivateKey
        );

        let (raw_ff, pk_ff) = find_clamped_key_with_pub_prefix(0xFF);
        assert_eq!(pk_ff[0], 0xFF);
        assert_eq!(raw_ff[0] & 0x07, 0);
        assert_eq!(raw_ff[31] & 0xC0, 0x40);
        assert_eq!(
            ExpandedPrivateKey::from_slice(&raw_ff).unwrap_err(),
            CryptoError::InvalidPrivateKey
        );

        let (raw_ok, pk_ok) = find_clamped_key_with_pub_prefix(0x42);
        assert_eq!(pk_ok[0], 0x42);
        let accepted = ExpandedPrivateKey::from_slice(&raw_ok).expect("valid non-reserved prefix");
        assert_eq!(accepted.public_key(), pk_ok);
    }
}
