use crate::error::StorageError;

pub type UuidBytes = [u8; 16];
pub type BleMacBytes = [u8; 6];
pub type RoomAuthorPrefixBytes = [u8; 4];

#[cfg(feature = "uniffi")]
type StoreUuidBytes = [u8; 16];

#[cfg(feature = "uniffi")]
uniffi::custom_type!(StoreUuidBytes, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| {
        let len = v.len();
        v.try_into()
            .map_err(|_| uniffi::deps::anyhow::anyhow!("UuidBytes must be 16 bytes, got {len}"))
    },
});

#[cfg(feature = "uniffi")]
type StoreBleMacBytes = [u8; 6];

#[cfg(feature = "uniffi")]
uniffi::custom_type!(StoreBleMacBytes, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| {
        let len = v.len();
        v.try_into()
            .map_err(|_| uniffi::deps::anyhow::anyhow!("BleMacBytes must be 6 bytes, got {len}"))
    },
});

#[cfg(feature = "uniffi")]
type StoreRoomAuthorPrefixBytes = [u8; 4];

#[cfg(feature = "uniffi")]
uniffi::custom_type!(StoreRoomAuthorPrefixBytes, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| {
        let len = v.len();
        v.try_into().map_err(|_| {
            uniffi::deps::anyhow::anyhow!("RoomAuthorPrefixBytes must be 4 bytes, got {len}")
        })
    },
});

#[cfg(feature = "uniffi")]
type StoreSha256Bytes = [u8; 32];

#[cfg(feature = "uniffi")]
uniffi::custom_type!(StoreSha256Bytes, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| {
        let len = v.len();
        v.try_into()
            .map_err(|_| uniffi::deps::anyhow::anyhow!("Sha256Bytes must be 32 bytes, got {len}"))
    },
});

pub fn new_uuid_v4() -> Result<UuidBytes, StorageError> {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).map_err(|_| StorageError::RandomnessUnavailable)?;
    bytes[6] = (bytes[6] & 0x0F) | 0x40;
    bytes[8] = (bytes[8] & 0x3F) | 0x80;
    Ok(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use mc1_codecs::{format_uuid_upper, parse_uuid};
    use std::collections::HashSet;

    #[test]
    fn new_uuid_v4_emits_unique_rfc4122_uuids() {
        let mut seen = HashSet::new();
        for _ in 0..32 {
            let id = new_uuid_v4().expect("random uuid");
            assert_eq!(id[6] >> 4, 4);
            assert_eq!(id[8] >> 6, 2);
            let formatted = format_uuid_upper(&id);
            assert_eq!(parse_uuid(&formatted), Some(id));
            assert!(seen.insert(id));
        }
    }
}
