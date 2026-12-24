use core::sync::atomic::{AtomicBool, Ordering};

use curve25519_dalek::edwards::EdwardsPoint;
use sha2::{Digest, Sha256, Sha512};
use zeroize::Zeroizing;

use crate::{ExpandedPrivateKey, decode_hex_nibble, types::define_error};

define_error! {
    KeygenError {
        InvalidPrefix => "prefix must be 1 to 4 hexadecimal characters",
        ReservedPrefix => "prefix starting with 00 or FF is reserved by firmware",
        MaxAttemptsExceeded => "exceeded max attempts without matching vanity prefix",
        Cancelled => "key generation cancelled",
    }
}

#[derive(Debug)]
pub struct GeneratedIdentity {
    pub expanded_private_key: ExpandedPrivateKey,
    pub public_key: [u8; 32],
}

pub fn generate_identity_seeded(
    master_seed: &[u8; 32],
    hex_prefix: Option<&str>,
    cancel: Option<&AtomicBool>,
) -> Result<GeneratedIdentity, KeygenError> {
    let ascii = match hex_prefix {
        None => &[][..],
        Some("") => return Err(KeygenError::InvalidPrefix),
        Some(s) if s.len() <= 4 => s.as_bytes(),
        Some(_) => return Err(KeygenError::InvalidPrefix),
    };
    let (mut target, mut mask) = (0u16, 0u16);
    for (i, &ch) in ascii.iter().enumerate() {
        let shift = (3 - i) * 4;
        target |= u16::from(decode_hex_nibble(ch).ok_or(KeygenError::InvalidPrefix)?) << shift;
        mask |= 0x0F << shift;
    }
    if ascii.len() >= 2 && matches!(target >> 8, 0x00 | 0xFF) {
        return Err(KeygenError::ReservedPrefix);
    }
    let mut h = Sha256::new();
    let max_attempts = [10_000, 10_000, 10_000, 4_096 * 20, 65_536 * 20][ascii.len()];
    let mut expanded = Zeroizing::new([0u8; 64]);
    let mut seed_hash = Zeroizing::new([0u8; 32]);
    let mut scalar = Zeroizing::new([0u8; 32]);
    for attempt in 0u32..max_attempts {
        if (attempt & 0xFF) == 0 && cancel.is_some_and(|f| f.load(Ordering::Relaxed)) {
            return Err(KeygenError::Cancelled);
        }
        h.update(master_seed);
        h.update(attempt.to_le_bytes());
        seed_hash.copy_from_slice(&h.finalize_reset());
        expanded.copy_from_slice(&Sha512::digest(*seed_hash));
        expanded[0] &= 0xF8;
        expanded[31] = (expanded[31] & 0x3F) | 0x40;
        scalar.copy_from_slice(&expanded[..32]);
        let pk = EdwardsPoint::mul_base_clamped(*scalar)
            .compress()
            .to_bytes();
        if !matches!(pk[0], 0x00 | 0xFF) && (u16::from_be_bytes([pk[0], pk[1]]) & mask) == target {
            return Ok(GeneratedIdentity {
                expanded_private_key: ExpandedPrivateKey::from_slice(&*expanded)
                    .expect("clamped 64-byte expanded private key"),
                public_key: pk,
            });
        }
    }
    Err(KeygenError::MaxAttemptsExceeded)
}
