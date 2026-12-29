use core::{fmt, ops::Deref};
use meshcore::{Secret, decode_hex_nibble};
use sha2::{Digest, Sha256};
use zeroize::{Zeroize, ZeroizeOnDrop};

const UUID_BYTE_LEN: usize = 16;
const UUID_STR_LEN: usize = 36;
const PUBLIC_KEY_BYTE_LEN: usize = 32;
const CHANNEL_SECRET_BYTE_LEN: usize = 16;
const SEED_BYTE_LEN: usize = 32;
const VCONTACT_DOMAIN_TAG: &[u8] = b"zc-vcontact";

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct RadioId(pub [u8; UUID_BYTE_LEN]);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct DeviceId(pub [u8; UUID_BYTE_LEN]);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ChannelId(pub [u8; UUID_BYTE_LEN]);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ContactId(pub [u8; UUID_BYTE_LEN]);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct PublicKey(pub [u8; PUBLIC_KEY_BYTE_LEN]);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ChannelSlotIndex(pub u8);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct LinkGeneration(pub u64);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct MonotonicMillis(pub u64);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct UnixSeconds(pub u32);

#[derive(Clone, PartialEq, Eq, Zeroize, ZeroizeOnDrop)]
pub struct ChannelSecret16([u8; CHANNEL_SECRET_BYTE_LEN]);

impl ChannelSecret16 {
    pub const fn new(bytes: [u8; CHANNEL_SECRET_BYTE_LEN]) -> Self {
        Self(bytes)
    }

    pub const fn as_bytes(&self) -> &[u8; CHANNEL_SECRET_BYTE_LEN] {
        &self.0
    }

    pub fn from_secret(secret: Secret<[u8; CHANNEL_SECRET_BYTE_LEN]>) -> Self {
        Self(*secret)
    }

    pub fn into_secret(self) -> Secret<[u8; CHANNEL_SECRET_BYTE_LEN]> {
        Secret::new(self.0)
    }
}

impl fmt::Debug for ChannelSecret16 {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ChannelSecret16([REDACTED])")
    }
}

impl Deref for ChannelSecret16 {
    type Target = [u8; CHANNEL_SECRET_BYTE_LEN];

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl AsRef<[u8]> for ChannelSecret16 {
    fn as_ref(&self) -> &[u8] {
        &self.0
    }
}

impl From<[u8; CHANNEL_SECRET_BYTE_LEN]> for ChannelSecret16 {
    fn from(bytes: [u8; CHANNEL_SECRET_BYTE_LEN]) -> Self {
        Self(bytes)
    }
}

impl From<Secret<[u8; CHANNEL_SECRET_BYTE_LEN]>> for ChannelSecret16 {
    fn from(secret: Secret<[u8; CHANNEL_SECRET_BYTE_LEN]>) -> Self {
        Self::from_secret(secret)
    }
}

impl From<ChannelSecret16> for Secret<[u8; CHANNEL_SECRET_BYTE_LEN]> {
    fn from(secret: ChannelSecret16) -> Self {
        secret.into_secret()
    }
}

#[derive(Clone, PartialEq, Eq, Zeroize, ZeroizeOnDrop)]
pub struct Seed32([u8; SEED_BYTE_LEN]);

impl Seed32 {
    pub const fn new(bytes: [u8; SEED_BYTE_LEN]) -> Self {
        Self(bytes)
    }

    pub const fn as_bytes(&self) -> &[u8; SEED_BYTE_LEN] {
        &self.0
    }

    pub fn from_secret(secret: Secret<[u8; SEED_BYTE_LEN]>) -> Self {
        Self(*secret)
    }

    pub fn into_secret(self) -> Secret<[u8; SEED_BYTE_LEN]> {
        Secret::new(self.0)
    }
}

impl fmt::Debug for Seed32 {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Seed32([REDACTED])")
    }
}

impl Deref for Seed32 {
    type Target = [u8; SEED_BYTE_LEN];

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl AsRef<[u8]> for Seed32 {
    fn as_ref(&self) -> &[u8] {
        &self.0
    }
}

impl From<[u8; SEED_BYTE_LEN]> for Seed32 {
    fn from(bytes: [u8; SEED_BYTE_LEN]) -> Self {
        Self(bytes)
    }
}

impl From<Secret<[u8; SEED_BYTE_LEN]>> for Seed32 {
    fn from(secret: Secret<[u8; SEED_BYTE_LEN]>) -> Self {
        Self::from_secret(secret)
    }
}

impl From<Seed32> for Secret<[u8; SEED_BYTE_LEN]> {
    fn from(seed: Seed32) -> Self {
        seed.into_secret()
    }
}

#[cfg(feature = "uniffi")]
mod uniffi_types {
    use super::*;

    fn try_fixed<const N: usize>(bytes: Vec<u8>, label: &str) -> uniffi::Result<[u8; N]> {
        let len = bytes.len();
        bytes
            .try_into()
            .map_err(|_| uniffi::deps::anyhow::anyhow!("{label} must be {N} bytes, got {len}"))
    }

    fn try_fixed_secret<const N: usize>(
        mut bytes: Vec<u8>,
        label: &str,
    ) -> uniffi::Result<[u8; N]> {
        let len = bytes.len();
        let res = <[u8; N]>::try_from(bytes.as_slice())
            .map_err(|_| uniffi::deps::anyhow::anyhow!("{label} must be {N} bytes, got {len}"));
        bytes.zeroize();
        res
    }

    uniffi::custom_type!(RadioId, Vec<u8>, {
        lower: |v| v.0.to_vec(),
        try_lift: |v| try_fixed::<UUID_BYTE_LEN>(v, "RadioId").map(RadioId),
    });
    uniffi::custom_type!(DeviceId, Vec<u8>, {
        lower: |v| v.0.to_vec(),
        try_lift: |v| try_fixed::<UUID_BYTE_LEN>(v, "DeviceId").map(DeviceId),
    });
    uniffi::custom_type!(ChannelId, Vec<u8>, {
        lower: |v| v.0.to_vec(),
        try_lift: |v| try_fixed::<UUID_BYTE_LEN>(v, "ChannelId").map(ChannelId),
    });
    uniffi::custom_type!(ContactId, Vec<u8>, {
        lower: |v| v.0.to_vec(),
        try_lift: |v| try_fixed::<UUID_BYTE_LEN>(v, "ContactId").map(ContactId),
    });
    uniffi::custom_type!(PublicKey, Vec<u8>, {
        lower: |v| v.0.to_vec(),
        try_lift: |v| try_fixed::<PUBLIC_KEY_BYTE_LEN>(v, "PublicKey").map(PublicKey),
    });
    uniffi::custom_type!(ChannelSecret16, Vec<u8>, {
        lower: |v| v.as_bytes().to_vec(),
        try_lift: |v| {
            try_fixed_secret::<CHANNEL_SECRET_BYTE_LEN>(v, "ChannelSecret16")
                .map(ChannelSecret16::new)
        },
    });
    uniffi::custom_type!(Seed32, Vec<u8>, {
        lower: |v| v.as_bytes().to_vec(),
        try_lift: |v| try_fixed_secret::<SEED_BYTE_LEN>(v, "Seed32").map(Seed32::new),
    });
    uniffi::custom_type!(ChannelSlotIndex, u8, {
        lower: |v| v.0,
        try_lift: |v| Ok(ChannelSlotIndex(v)),
    });
    uniffi::custom_type!(LinkGeneration, u64, {
        lower: |v| v.0,
        try_lift: |v| Ok(LinkGeneration(v)),
    });
    uniffi::custom_type!(MonotonicMillis, u64, {
        lower: |v| v.0,
        try_lift: |v| Ok(MonotonicMillis(v)),
    });
    uniffi::custom_type!(UnixSeconds, u32, {
        lower: |v| v.0,
        try_lift: |v| Ok(UnixSeconds(v)),
    });
}

pub fn format_uuid_upper(bytes: &[u8; UUID_BYTE_LEN]) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut buf = [0u8; UUID_STR_LEN];
    let mut out = 0;
    for (i, &b) in bytes.iter().enumerate() {
        if matches!(i, 4 | 6 | 8 | 10) {
            buf[out] = b'-';
            out += 1;
        }
        buf[out] = HEX[(b >> 4) as usize];
        buf[out + 1] = HEX[(b & 0x0F) as usize];
        out += 2;
    }
    String::from(core::str::from_utf8(&buf).expect("ASCII hex UUID"))
}

pub fn parse_uuid(s: &str) -> Option<[u8; UUID_BYTE_LEN]> {
    let raw = s.as_bytes();
    if raw.len() != UUID_STR_LEN {
        return None;
    }
    for hyphen_idx in [8usize, 13, 18, 23] {
        if raw[hyphen_idx] != b'-' {
            return None;
        }
    }

    let mut out = [0u8; UUID_BYTE_LEN];
    let mut dst_idx = 0usize;
    for range in [0..8, 9..13, 14..18, 19..23, 24..36] {
        let (pairs, _) = raw[range].as_chunks::<2>();
        for &[hi_c, lo_c] in pairs {
            out[dst_idx] = (decode_hex_nibble(hi_c)? << 4) | decode_hex_nibble(lo_c)?;
            dst_idx += 1;
        }
    }
    Some(out)
}

pub fn derive_device_uuid_bytes(public_key: &[u8]) -> [u8; UUID_BYTE_LEN] {
    let digest = Sha256::digest(public_key);
    let mut out = [0u8; UUID_BYTE_LEN];
    out.copy_from_slice(&digest[..UUID_BYTE_LEN]);
    out
}

pub fn derive_device_id(public_key: &PublicKey) -> DeviceId {
    DeviceId(derive_device_uuid_bytes(&public_key.0))
}

pub fn zc_vcontact_public_key(self_public_key: &[u8]) -> Option<[u8; PUBLIC_KEY_BYTE_LEN]> {
    if self_public_key.len() != PUBLIC_KEY_BYTE_LEN {
        return None;
    }
    let mut h = Sha256::new();
    h.update(VCONTACT_DOMAIN_TAG);
    h.update(self_public_key);
    Some(h.finalize().into())
}
