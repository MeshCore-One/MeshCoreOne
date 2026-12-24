#![cfg_attr(not(feature = "uniffi"), no_std)]
#![cfg_attr(not(feature = "uniffi"), forbid(unsafe_code))]

extern crate alloc;

#[cfg(feature = "uniffi")]
uniffi::setup_scaffolding!();

#[cfg(feature = "uniffi")]
mod uniffi_types {
    use crate::ContactFlags;
    use alloc::vec::Vec;

    type MeshAckCode4 = [u8; 4];
    type MeshPublicKeyPrefix6 = [u8; 6];
    type MeshStatusTailBytes8 = [u8; 8];
    type MeshPublicKey32 = [u8; 32];

    fn try_fixed<const N: usize>(bytes: Vec<u8>, label: &str) -> uniffi::Result<[u8; N]> {
        let len = bytes.len();
        bytes
            .try_into()
            .map_err(|_| uniffi::deps::anyhow::anyhow!("{label} must be {N} bytes, got {len}"))
    }

    uniffi::custom_type!(MeshAckCode4, Vec<u8>, {
        remote,
        lower: |v| v.to_vec(),
        try_lift: |v| try_fixed::<4>(v, "MeshAckCode4"),
    });
    uniffi::custom_type!(MeshPublicKeyPrefix6, Vec<u8>, {
        remote,
        lower: |v| v.to_vec(),
        try_lift: |v| try_fixed::<6>(v, "MeshPublicKeyPrefix6"),
    });
    uniffi::custom_type!(MeshStatusTailBytes8, Vec<u8>, {
        remote,
        lower: |v| v.to_vec(),
        try_lift: |v| try_fixed::<8>(v, "MeshStatusTailBytes8"),
    });
    uniffi::custom_type!(MeshPublicKey32, Vec<u8>, {
        remote,
        lower: |v| v.to_vec(),
        try_lift: |v| try_fixed::<32>(v, "MeshPublicKey32"),
    });
    uniffi::custom_type!(ContactFlags, u8, {
        lower: |v| v.0,
        try_lift: |v| Ok(ContactFlags(v)),
    });
}

pub mod lpp;

mod cli;
mod command;
mod crypto;
mod frame;
mod keygen;
mod types;
mod wire;

pub use {cli::*, command::*, crypto::*, frame::*, keygen::*, types::*, wire::*};
