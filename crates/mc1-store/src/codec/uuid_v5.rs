use crate::channel_slots::canonical_channel_secret;
use crate::codec::uuid_v4::UuidBytes;
use crate::error::StorageError;
use meshcore::encode_hex_lower;

pub const NS_URL: UuidBytes = [
    0x6b, 0xa7, 0xb8, 0x11, 0x9d, 0xad, 0x11, 0xd1, 0x80, 0xb4, 0x00, 0xc0, 0x4f, 0xd4, 0x30, 0xc8,
];

pub const NS_RADIO: UuidBytes = uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/radio");
pub const NS_LEGACY_KEYLESS_RADIO: UuidBytes = uuid_v5_const(
    &NS_URL,
    b"https://meshcoreone.com/ns/v1/legacy-keyless-radio",
);
pub const NS_CONTACT: UuidBytes = uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/contact");
pub const NS_CHANNEL: UuidBytes = uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/channel");
pub const NS_ROOM: UuidBytes = uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/room");
pub const NS_ADMIN: UuidBytes = uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/admin");
pub const NS_BLOCKED_SENDER: UuidBytes =
    uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/blocked-sender");
pub const NS_MESSAGE: UuidBytes = uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/message");
pub const NS_ROOM_MESSAGE: UuidBytes =
    uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/room-message");
pub const NS_REACTION: UuidBytes =
    uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/reaction");
pub const NS_MESSAGE_REPEAT: UuidBytes =
    uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/message-repeat");
pub const NS_TRACE_PATH: UuidBytes =
    uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/trace-path");
pub const NS_DISCOVERED_NODE: UuidBytes =
    uuid_v5_const(&NS_URL, b"https://meshcoreone.com/ns/v1/discovered-node");

#[derive(Clone)]
struct Sha1State {
    h: [u32; 5],
    block: [u8; 64],
    block_len: usize,
    total_len: u64,
}

impl Sha1State {
    const fn new() -> Self {
        Self {
            h: [
                0x6745_2301,
                0xEFCD_AB89,
                0x98BA_DCFE,
                0x1032_5476,
                0xC3D2_E1F0,
            ],
            block: [0u8; 64],
            block_len: 0,
            total_len: 0,
        }
    }

    const fn compress(mut h: [u32; 5], block: &[u8; 64]) -> [u32; 5] {
        let mut w = [0u32; 80];
        let mut i = 0;
        while i < 16 {
            let b = i * 4;
            w[i] = u32::from_be_bytes([block[b], block[b + 1], block[b + 2], block[b + 3]]);
            i += 1;
        }
        while i < 80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
            i += 1;
        }

        let (mut a, mut b, mut c, mut d, mut e) = (h[0], h[1], h[2], h[3], h[4]);
        let mut t = 0;
        while t < 80 {
            let (f, k) = if t < 20 {
                ((b & c) | ((!b) & d), 0x5A82_7999)
            } else if t < 40 {
                (b ^ c ^ d, 0x6ED9_EBA1)
            } else if t < 60 {
                ((b & c) | (b & d) | (c & d), 0x8F1B_BCDC)
            } else {
                (b ^ c ^ d, 0xCA62_C1D6)
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(w[t]);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
            t += 1;
        }

        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
        h
    }

    const fn update(mut self, data: &[u8]) -> Self {
        let mut idx = 0;
        while idx < data.len() {
            self.block[self.block_len] = data[idx];
            self.block_len += 1;
            self.total_len += 1;
            if self.block_len == 64 {
                self.h = Self::compress(self.h, &self.block);
                self.block_len = 0;
            }
            idx += 1;
        }
        self
    }

    const fn finalize(mut self) -> [u8; 20] {
        let bit_len = self.total_len * 8;
        self.block[self.block_len] = 0x80;
        self.block_len += 1;

        if self.block_len > 56 {
            while self.block_len < 64 {
                self.block[self.block_len] = 0;
                self.block_len += 1;
            }
            self.h = Self::compress(self.h, &self.block);
            self.block_len = 0;
        }

        while self.block_len < 56 {
            self.block[self.block_len] = 0;
            self.block_len += 1;
        }
        let len_bytes = bit_len.to_be_bytes();
        let mut j = 0;
        while j < 8 {
            self.block[56 + j] = len_bytes[j];
            j += 1;
        }
        self.h = Self::compress(self.h, &self.block);

        let mut out = [0u8; 20];
        let mut w_idx = 0;
        while w_idx < 5 {
            let word = self.h[w_idx].to_be_bytes();
            out[w_idx * 4] = word[0];
            out[w_idx * 4 + 1] = word[1];
            out[w_idx * 4 + 2] = word[2];
            out[w_idx * 4 + 3] = word[3];
            w_idx += 1;
        }
        out
    }
}

const fn seal_uuid_v5(digest: [u8; 20]) -> UuidBytes {
    let mut out = [0u8; 16];
    let mut i = 0;
    while i < 16 {
        out[i] = digest[i];
        i += 1;
    }
    out[6] = (out[6] & 0x0F) | 0x50;
    out[8] = (out[8] & 0x3F) | 0x80;
    out
}

pub const fn uuid_v5_const(namespace: &UuidBytes, name: &[u8]) -> UuidBytes {
    let digest = Sha1State::new().update(namespace).update(name).finalize();
    seal_uuid_v5(digest)
}

pub fn uuid_v5(namespace: &UuidBytes, name: &[u8]) -> UuidBytes {
    uuid_v5_const(namespace, name)
}

pub fn uuid_v5_parts(namespace: &UuidBytes, parts: &[&[u8]]) -> UuidBytes {
    let mut st = Sha1State::new().update(namespace);
    for part in parts {
        st = st.update(part);
    }
    seal_uuid_v5(st.finalize())
}

pub fn derive_radio_id(initial_public_key: &[u8]) -> UuidBytes {
    uuid_v5(&NS_RADIO, initial_public_key)
}

pub fn derive_legacy_keyless_radio_id(legacy_radio_id: &UuidBytes) -> UuidBytes {
    uuid_v5(&NS_LEGACY_KEYLESS_RADIO, legacy_radio_id)
}

pub fn derive_radio_id_or_legacy_fallback(
    public_key: &[u8],
    legacy_radio_id: &UuidBytes,
) -> UuidBytes {
    if public_key.len() == 32 && public_key.iter().any(|&b| b != 0) {
        derive_radio_id(public_key)
    } else {
        derive_legacy_keyless_radio_id(legacy_radio_id)
    }
}

pub fn derive_legacy_keyless_placeholder_public_key(canonical_radio_id: &UuidBytes) -> [u8; 32] {
    let mut pk = [0u8; 32];
    pk[..16].copy_from_slice(canonical_radio_id);
    pk[16..].copy_from_slice(&uuid_v5(&NS_LEGACY_KEYLESS_RADIO, canonical_radio_id));
    pk
}

pub fn normalize_migrated_radio_public_key(
    public_key: &[u8],
    canonical_radio_id: &UuidBytes,
) -> Vec<u8> {
    if public_key.len() == 32 && public_key.iter().any(|&b| b != 0) {
        public_key.to_vec()
    } else {
        derive_legacy_keyless_placeholder_public_key(canonical_radio_id).to_vec()
    }
}

pub fn derive_contact_id(radio_id: &UuidBytes, contact_public_key: &[u8]) -> UuidBytes {
    uuid_v5_parts(&NS_CONTACT, &[radio_id, contact_public_key])
}

pub fn derive_channel_id(radio_id: &UuidBytes, secret: &[u8]) -> UuidBytes {
    let canon = canonical_channel_secret(secret);
    let mut padded_32 = [0u8; 32];
    if canon.len() <= 32 {
        padded_32[..canon.len()].copy_from_slice(canon);
        uuid_v5_parts(&NS_CHANNEL, &[radio_id, &padded_32])
    } else {
        uuid_v5_parts(&NS_CHANNEL, &[radio_id, canon])
    }
}

pub fn derive_room_membership_id(radio_id: &UuidBytes, room_public_key: &[u8]) -> UuidBytes {
    uuid_v5_parts(&NS_ROOM, &[radio_id, room_public_key])
}

pub fn derive_remote_admin_target_id(radio_id: &UuidBytes, node_public_key: &[u8]) -> UuidBytes {
    uuid_v5_parts(&NS_ADMIN, &[radio_id, node_public_key])
}

pub fn derive_blocked_channel_sender_id(radio_id: &UuidBytes, name: &str) -> UuidBytes {
    uuid_v5_parts(&NS_BLOCKED_SENDER, &[radio_id, name.trim().as_bytes()])
}

pub fn derive_message_id(radio_id: &UuidBytes, canonical_dedup_key: &str) -> UuidBytes {
    uuid_v5_parts(&NS_MESSAGE, &[radio_id, canonical_dedup_key.as_bytes()])
}

pub fn outgoing_message_dedup_key(conv_id: &UuidBytes, client_ts_ms: i64, nonce: &[u8]) -> String {
    format!(
        "out:v1:{}:{client_ts_ms}:{}",
        encode_hex_lower(conv_id),
        encode_hex_lower(nonce)
    )
}

pub fn derive_room_message_id(
    room_membership_id: &UuidBytes,
    canonical_dedup_key: &str,
) -> UuidBytes {
    uuid_v5_parts(
        &NS_ROOM_MESSAGE,
        &[room_membership_id, canonical_dedup_key.as_bytes()],
    )
}

pub fn outgoing_room_message_dedup_key(
    room_membership_id: &UuidBytes,
    client_ts_ms: i64,
    nonce: &[u8],
) -> String {
    format!(
        "out:v1:{}:{client_ts_ms}:{}",
        encode_hex_lower(room_membership_id),
        encode_hex_lower(nonce)
    )
}

pub fn derive_reaction_id(message_id: &UuidBytes, sender_name: &str, emoji: &str) -> UuidBytes {
    let sender_bytes = sender_name.as_bytes();
    let sender_len = (sender_bytes.len() as u32).to_be_bytes();
    uuid_v5_parts(
        &NS_REACTION,
        &[message_id, &sender_len, sender_bytes, emoji.as_bytes()],
    )
}

pub fn derive_message_repeat_id(
    message_id: &UuidBytes,
    path_length: u8,
    path_nodes: &[u8],
    received_at_ms: i64,
    rx_log_entry_id: Option<&UuidBytes>,
    ordinal: i64,
) -> UuidBytes {
    let path_len_u32 = (path_nodes.len() as u32).to_be_bytes();
    let recv_bytes = received_at_ms.to_be_bytes();
    let ord_bytes = ordinal.to_be_bytes();
    match rx_log_entry_id {
        Some(rx_id) => uuid_v5_parts(
            &NS_MESSAGE_REPEAT,
            &[
                message_id,
                &[path_length],
                &path_len_u32,
                path_nodes,
                &[1],
                rx_id,
            ],
        ),
        None => uuid_v5_parts(
            &NS_MESSAGE_REPEAT,
            &[
                message_id,
                &[path_length],
                &path_len_u32,
                path_nodes,
                &[0],
                &recv_bytes,
                &ord_bytes,
            ],
        ),
    }
}

pub fn derive_trace_path_id(radio_id: &UuidBytes, path_bytes: &[u8], hash_width: u8) -> UuidBytes {
    uuid_v5_parts(&NS_TRACE_PATH, &[radio_id, &[hash_width], path_bytes])
}

pub fn derive_discovered_node_id(radio_id: &UuidBytes, node_public_key: &[u8]) -> UuidBytes {
    uuid_v5_parts(&NS_DISCOVERED_NODE, &[radio_id, node_public_key])
}

pub fn secs_f64_to_ms(secs: f64, field: &'static str) -> Result<i64, StorageError> {
    if !secs.is_finite() {
        return Err(StorageError::NonFiniteFloat { field });
    }
    let scaled = (secs * 1_000.0).round();
    if scaled <= i64::MIN as f64 {
        Ok(i64::MIN)
    } else if scaled >= i64::MAX as f64 {
        Ok(i64::MAX)
    } else {
        Ok(scaled as i64)
    }
}

pub fn opt_secs_f64_to_ms(
    secs: Option<f64>,
    field: &'static str,
) -> Result<Option<i64>, StorageError> {
    secs.map(|v| secs_f64_to_ms(v, field)).transpose()
}

pub fn ms_to_secs_f64(ms: i64) -> f64 {
    (ms as f64) / 1_000.0
}

pub const fn unix_secs_to_ms(secs: u32) -> i64 {
    (secs as i64) * 1_000
}

pub const fn ms_to_unix_secs_floor(ms: i64) -> u32 {
    if ms <= 0 {
        0
    } else {
        let s = ms / 1_000;
        if s > u32::MAX as i64 {
            u32::MAX
        } else {
            s as u32
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use mc1_codecs::{format_uuid_upper, parse_uuid};
    use std::collections::HashSet;

    #[test]
    fn uuid_v5_matches_rfc9562_appendix_b2_test_vector() {
        let ns_dns = parse_uuid("6ba7b810-9dad-11d1-80b4-00c04fd430c8").unwrap();
        let derived = uuid_v5(&ns_dns, b"www.example.com");
        assert_eq!(derived[6] >> 4, 5);
        assert_eq!(derived[8] >> 6, 2);
        assert_eq!(
            format_uuid_upper(&derived),
            "2ED6657D-E927-568B-95E1-2665A8AEA6A2"
        );
    }

    #[test]
    fn domain_namespaces_are_distinct_and_derivations_converge() {
        let namespaces = [
            NS_RADIO,
            NS_LEGACY_KEYLESS_RADIO,
            NS_CONTACT,
            NS_CHANNEL,
            NS_ROOM,
            NS_ADMIN,
            NS_BLOCKED_SENDER,
            NS_MESSAGE,
            NS_ROOM_MESSAGE,
            NS_REACTION,
            NS_MESSAGE_REPEAT,
            NS_TRACE_PATH,
            NS_DISCOVERED_NODE,
        ];
        let set: HashSet<UuidBytes> = namespaces.into_iter().collect();
        assert_eq!(set.len(), namespaces.len());

        let pk = [0x42u8; 32];
        let rid = derive_radio_id(&pk);
        assert_eq!(rid, derive_radio_id(&pk));
        assert_ne!(rid, derive_contact_id(&rid, &pk));
        assert_ne!(
            derive_contact_id(&rid, &pk),
            derive_room_membership_id(&rid, &pk)
        );
        assert_ne!(
            derive_room_membership_id(&rid, &pk),
            derive_remote_admin_target_id(&rid, &pk)
        );

        let secret16 = [0xABu8; 16];
        let mut secret32_padded = [0u8; 32];
        secret32_padded[..16].copy_from_slice(&secret16);
        assert_eq!(
            derive_channel_id(&rid, &secret16),
            derive_channel_id(&rid, &secret32_padded),
            "16-byte and zero-padded 32-byte representations of the same PSK must derive identical Channel.id"
        );
    }
}
