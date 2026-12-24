pub use mc1_store::codec::uuid_v4::UuidBytes;

pub type PublicKey32 = [u8; 32];
pub type PublicKeyPrefix6 = [u8; 6];
pub type AckCode4 = [u8; 4];
pub type StatusTailBytes8 = [u8; 8];

fn try_fixed<const N: usize>(bytes: Vec<u8>, label: &str) -> uniffi::Result<[u8; N]> {
    let len = bytes.len();
    bytes
        .try_into()
        .map_err(|_| uniffi::deps::anyhow::anyhow!("{label} must be {N} bytes, got {len}"))
}

uniffi::custom_type!(UuidBytes, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<16>(v, "UuidBytes"),
});
uniffi::custom_type!(PublicKey32, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<32>(v, "PublicKey32"),
});
uniffi::custom_type!(PublicKeyPrefix6, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<6>(v, "PublicKeyPrefix6"),
});
uniffi::custom_type!(AckCode4, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<4>(v, "AckCode4"),
});
uniffi::custom_type!(StatusTailBytes8, Vec<u8>, {
    remote,
    lower: |v| v.to_vec(),
    try_lift: |v| try_fixed::<8>(v, "StatusTailBytes8"),
});
