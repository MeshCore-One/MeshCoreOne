use meshcore::{encode_hex_lower, encode_hex_upper};
use sha2::{Digest, Sha256};

const DEDUP_HASH_PREFIX_BYTES: usize = 4;
const DOMAIN_CHANNEL_TEXT_V1: &[u8] = b"mc1.dedup.ch_text.v1";
const DOMAIN_CHANNEL_DATA_V1: &[u8] = b"mc1.dedup.ch_data.v1";
const DOMAIN_DM_V1: &[u8] = b"mc1.dedup.dm.v1";

pub fn channel_text_dedup_key(
    canonical_secret: &[u8; 16],
    wire_sender_ts: u32,
    sender_node_name: Option<&str>,
    body: &str,
) -> String {
    let mut hasher = Sha256::new();
    hasher.update(DOMAIN_CHANNEL_TEXT_V1);
    hasher.update(canonical_secret);
    hasher.update(wire_sender_ts.to_le_bytes());
    match sender_node_name {
        None => hasher.update([0u8]),
        Some(sender) => {
            hasher.update([1u8]);
            hasher.update((sender.len() as u64).to_le_bytes());
            hasher.update(sender.as_bytes());
        }
    }
    hasher.update(body.as_bytes());
    encode_hex_lower(&hasher.finalize())
}

pub fn channel_datagram_dedup_key(
    canonical_secret: &[u8; 16],
    data_type: u16,
    raw_datagram_bytes: &[u8],
) -> String {
    let mut hasher = Sha256::new();
    hasher.update(DOMAIN_CHANNEL_DATA_V1);
    hasher.update(canonical_secret);
    hasher.update(data_type.to_le_bytes());
    hasher.update(raw_datagram_bytes);
    encode_hex_lower(&hasher.finalize())
}

pub fn direct_message_dedup_key(
    sender_key_prefix: &[u8; 6],
    wire_sender_ts: u32,
    text_type: u8,
    body: &str,
) -> String {
    let mut hasher = Sha256::new();
    hasher.update(DOMAIN_DM_V1);
    hasher.update(sender_key_prefix);
    hasher.update(wire_sender_ts.to_le_bytes());
    hasher.update([text_type]);
    hasher.update(body.as_bytes());
    encode_hex_lower(&hasher.finalize())
}

pub(crate) fn content_hash_prefix_upper(text: &str) -> String {
    let digest = Sha256::digest(text.as_bytes());
    encode_hex_upper(&digest[..DEDUP_HASH_PREFIX_BYTES])
}

pub fn room_message_dedup_key(timestamp: u32, author_key_prefix: &[u8], text: &str) -> String {
    format!(
        "{timestamp}-{}-{}",
        encode_hex_upper(author_key_prefix),
        content_hash_prefix_upper(text)
    )
}
