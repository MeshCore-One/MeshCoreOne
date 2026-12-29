pub use mc1_store::codec::uuid_v4::UuidBytes;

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
