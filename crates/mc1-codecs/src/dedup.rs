use meshcore::{encode_hex_lower, encode_hex_upper};
use sha2::{Digest, Sha256};

use crate::identity::{ContactId, format_uuid_upper};

const DEDUP_HASH_PREFIX_BYTES: usize = 4;

fn content_hash_prefix_upper(text: &str) -> String {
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

pub fn channel_mco_image_dedup_key(channel_index: u8, data_field: &[u8]) -> String {
    format!("ch-{channel_index}-mcoimg-{}", encode_hex_lower(data_field))
}

pub fn channel_mesh_seq_dedup_key(channel_index: u8, data_field: &[u8]) -> String {
    format!("ch-{channel_index}-sq1-{}", encode_hex_lower(data_field))
}

pub fn content_based_dedup_key(
    contact_id: Option<&ContactId>,
    channel_index: Option<u8>,
    sender_node_name: Option<&str>,
    timestamp: u32,
    content: &str,
) -> String {
    let hash_prefix = content_hash_prefix_upper(content);
    if let Some(index) = channel_index {
        let sender = sender_node_name.unwrap_or("");
        format!("ch-{index}-{timestamp}-{sender}-{hash_prefix}")
    } else {
        let contact_segment = match contact_id {
            Some(id) => format_uuid_upper(&id.0),
            None => String::from("unknown"),
        };
        format!("dm-{contact_segment}-{timestamp}-{hash_prefix}")
    }
}
