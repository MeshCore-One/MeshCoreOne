use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, Fx};
use crate::sync_inbound::parse_channel_sender_and_body;
use crate::types::{EngineClock, EngineEffect};
use mc1_codecs::{
    PublicKey, RadioId, channel_datagram_dedup_key, channel_sender_display_names_match,
    channel_text_dedup_key,
};
use mc1_store::channel_slots::{PersistedChannelSlot, canonical_channel_secret};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::RxLogEntryDto;
use mc1_store::store::diagnostics::{
    ChannelMessageRegionUpdate, DECRYPT_STATUS_DM_NO_MATCHING_KEY, DECRYPT_STATUS_NO_MATCHING_KEY,
    DECRYPT_STATUS_NOT_APPLICABLE, DECRYPT_STATUS_SUCCESS, DmMessageRegionUpdate,
    RX_LOG_KEEP_COUNT, RxLogDecryptionUpdate, RxLogRegionUpdate,
};
use mc1_store::store::messages::{
    IncomingCanonicalContext, IncomingPathAdmission, MESSAGE_DIRECTION_INCOMING,
    MESSAGE_DIRECTION_OUTGOING,
};
use meshcore::{
    AES_BLOCK_LEN, ChannelSecret, ExpandedPrivateKey, MAC_LEN, ParsedRxLogData, PayloadType,
    RouteType, Secret, TextType, X25519PublicKey, calc_transport_code, channel_hash_bytes,
    decode_path_len, decrypt_channel, decrypt_channel_plaintext, decrypt_dm_with_shared,
    derive_scope_key, ed25519_public_to_x25519, encode_hex_lower, read_u16_le_at,
    verify_advert_signature, x25519_diffie_hellman,
};
use std::collections::{BTreeMap, BTreeSet};

const CHANNEL_HASH_LEN: usize = 1;
const DM_ADDR_PREFIX_LEN: usize = 2;
const MIN_CHANNEL_RX_PAYLOAD_LEN: usize = CHANNEL_HASH_LEN + MAC_LEN + AES_BLOCK_LEN;
const MIN_DM_RX_PAYLOAD_LEN: usize = DM_ADDR_PREFIX_LEN + MAC_LEN + AES_BLOCK_LEN;
const _: () = assert!(MIN_CHANNEL_RX_PAYLOAD_LEN == 19);
const _: () = assert!(MIN_DM_RX_PAYLOAD_LEN == 20);

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum DecodedChannelPayload {
    GroupText { sender_timestamp: u32, text: String },
    GroupData { data_type: u16, data: Vec<u8> },
}

impl DecodedChannelPayload {
    pub(crate) const fn sender_timestamp(&self) -> Option<u32> {
        match self {
            Self::GroupText {
                sender_timestamp, ..
            } => Some(*sender_timestamp),
            Self::GroupData { .. } => None,
        }
    }

    pub(crate) fn decoded_fields(&self) -> (Option<String>, Option<u16>, Option<Vec<u8>>) {
        match self {
            Self::GroupText { text, .. } => (Some(text.clone()), None, None),
            Self::GroupData { data_type, data } => (None, Some(*data_type), Some(data.clone())),
        }
    }
}

struct RxRepeatMeta {
    id: UuidBytes,
    received_at: f64,
    path_length: i64,
    path_nodes: Vec<u8>,
    snr: Option<f64>,
    rssi: Option<i64>,
    canonical_ctx: IncomingCanonicalContext,
}

impl RxRepeatMeta {
    fn from_entry(entry: &RxLogEntryDto) -> Self {
        Self {
            id: entry.id,
            received_at: entry.received_at,
            path_length: entry.path_length,
            path_nodes: entry.path_nodes.clone(),
            snr: entry.snr,
            rssi: entry.rssi,
            canonical_ctx: canonical_context_from_rx_entry(entry),
        }
    }
}

pub(crate) fn canonical_context_from_rx_entry(e: &RxLogEntryDto) -> IncomingCanonicalContext {
    IncomingCanonicalContext {
        route_type: (0..=3).contains(&e.route_type).then_some(e.route_type),
        region_scope: e.region_scope.clone(),
        region_scope_matches: e.region_scope_matches.clone(),
    }
}

fn channel_payload_type(byte: i64) -> Option<PayloadType> {
    let b = u8::try_from(byte).ok()?;
    (b == PayloadType::GroupText.as_byte())
        .then_some(PayloadType::GroupText)
        .or_else(|| (b == PayloadType::GroupData.as_byte()).then_some(PayloadType::GroupData))
}

fn match_regions<S: AsRef<str>>(
    scope_keys: &[(S, [u8; 16])],
    expected_transport_code0: u16,
    payload_type_bits: u8,
    payload: &[u8],
) -> Vec<String> {
    let mut m: Vec<String> = scope_keys
        .iter()
        .filter_map(|(name, key)| {
            let t = name.as_ref().trim();
            (!t.is_empty()
                && calc_transport_code(key, payload_type_bits, payload) == expected_transport_code0)
                .then(|| t.to_owned())
        })
        .collect();
    m.sort_unstable();
    m.dedup();
    m
}

fn resolve_flood_region(
    route_type: RouteType,
    transport_code: Option<&[u8]>,
    payload_type_bits: u8,
    packet_payload: &[u8],
    scope_key_cache: &[(String, [u8; 16])],
) -> (Option<String>, Vec<String>) {
    if !route_type.is_flood() || scope_key_cache.is_empty() {
        return (None, Vec::new());
    }
    let Some(expected_code0) = transport_code
        .and_then(|tc| read_u16_le_at(tc, 0))
        .filter(|&c| c != 0)
    else {
        return (None, Vec::new());
    };
    let matches = match_regions(
        scope_key_cache,
        expected_code0,
        payload_type_bits,
        packet_payload,
    );
    let unique = (matches.len() == 1).then(|| matches[0].clone());
    (unique, matches)
}

#[derive(Default)]
pub(crate) struct RxLogState {
    pub(crate) channel_secrets: BTreeMap<UuidBytes, ChannelSecret>,
    pub(crate) channel_ids_by_hash: BTreeMap<u8, Vec<UuidBytes>>,
    pub(crate) channel_names: BTreeMap<UuidBytes, String>,
    pub(crate) contact_x25519_by_key: BTreeMap<[u8; 32], X25519PublicKey>,
    pub(crate) contact_dm_secrets_by_key: BTreeMap<[u8; 32], Secret<[u8; 32]>>,
    pub(crate) scope_key_cache: Vec<(String, [u8; 16])>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum RxLogDecryptOutcome {
    Channel {
        channel_id: UuidBytes,
        channel_name: String,
        decoded: DecodedChannelPayload,
    },
    ChannelNoKey,
    DirectMessage {
        sender_timestamp: u32,
        text: Option<String>,
    },
    DirectMessageNoKey,
    NotApplicable,
}

impl RxLogState {
    pub(crate) fn has_contact_key(&self, pk: &[u8; 32]) -> bool {
        self.contact_x25519_by_key.contains_key(pk)
    }

    pub(crate) fn classify_and_decrypt(
        &self,
        payload_type: PayloadType,
        packet_payload: &[u8],
        self_public_key: Option<PublicKey>,
        radio_private_key: Option<&ExpandedPrivateKey>,
    ) -> RxLogDecryptOutcome {
        match payload_type {
            PayloadType::GroupText | PayloadType::GroupData => {
                if packet_payload.len() < MIN_CHANNEL_RX_PAYLOAD_LEN {
                    RxLogDecryptOutcome::NotApplicable
                } else if let Some((channel_id, channel_name, decoded)) =
                    self.decrypt_channel_payload(payload_type, packet_payload)
                {
                    RxLogDecryptOutcome::Channel {
                        channel_id,
                        channel_name,
                        decoded,
                    }
                } else {
                    RxLogDecryptOutcome::ChannelNoKey
                }
            }
            PayloadType::TextMessage => {
                if packet_payload.len() < MIN_DM_RX_PAYLOAD_LEN
                    || self_public_key.is_none_or(|pk| packet_payload[0] != pk.0[0])
                {
                    return RxLogDecryptOutcome::NotApplicable;
                }
                if radio_private_key.is_none() {
                    return RxLogDecryptOutcome::DirectMessageNoKey;
                }
                let mut start = [0u8; 32];
                start[0] = packet_payload[1];
                let mut end = [0xFFu8; 32];
                end[0] = packet_payload[1];
                for (_, shared) in self.contact_dm_secrets_by_key.range(start..=end) {
                    if let Ok(dm) = decrypt_dm_with_shared(packet_payload, shared) {
                        return if dm.text_type == TextType::PlainText {
                            RxLogDecryptOutcome::DirectMessage {
                                sender_timestamp: dm.timestamp_secs,
                                text: Some(dm.text),
                            }
                        } else {
                            RxLogDecryptOutcome::NotApplicable
                        };
                    }
                }
                RxLogDecryptOutcome::DirectMessageNoKey
            }
            _ => RxLogDecryptOutcome::NotApplicable,
        }
    }

    pub(crate) fn set_channels_from_slots(&mut self, slots: &[PersistedChannelSlot]) {
        self.channel_secrets.clear();
        self.channel_ids_by_hash.clear();
        self.channel_names.clear();
        let mut sorted: Vec<_> = slots.iter().collect();
        sorted.sort_by_key(|s| s.slot.0);
        for slot in sorted {
            let cid = slot.id.0;
            if self.channel_secrets.contains_key(&cid) {
                continue;
            }
            let secret = slot.secret.clone();
            let hash = channel_hash_bytes(secret.as_slice());
            self.channel_secrets.insert(cid, secret);
            self.channel_names.insert(cid, slot.name.clone());
            self.channel_ids_by_hash.entry(hash).or_default().push(cid);
        }
    }

    pub(crate) fn set_contact_keys_from_raw(
        &mut self,
        raw_by_prefix: impl IntoIterator<Item = (u8, Vec<Vec<u8>>)>,
        radio_private_key: Option<&ExpandedPrivateKey>,
    ) -> bool {
        let mut next_keys = BTreeSet::new();
        for (_, raw_keys) in raw_by_prefix {
            for pk in raw_keys {
                if let Ok(ed) = <[u8; 32]>::try_from(pk) {
                    next_keys.insert(ed);
                }
            }
        }
        self.contact_x25519_by_key
            .retain(|k, _| next_keys.contains(k));
        self.contact_dm_secrets_by_key
            .retain(|k, _| next_keys.contains(k));
        let x25519_secret = radio_private_key.map(ExpandedPrivateKey::x25519_secret);
        let mut added = false;
        for ed in next_keys {
            if let Some(peer) = self.contact_x25519_by_key.get(&ed) {
                if let Some(ref secret) = x25519_secret
                    && !self.contact_dm_secrets_by_key.contains_key(&ed)
                    && let Ok(shared) = x25519_diffie_hellman(secret, peer)
                {
                    self.contact_dm_secrets_by_key.insert(ed, shared);
                    added = true;
                }
                continue;
            }
            if let Ok(peer) = ed25519_public_to_x25519(&ed) {
                if let Some(ref secret) = x25519_secret
                    && let Ok(shared) = x25519_diffie_hellman(secret, &peer)
                {
                    self.contact_dm_secrets_by_key.insert(ed, shared);
                }
                self.contact_x25519_by_key.insert(ed, peer);
                added = true;
            }
        }
        added
    }

    pub(crate) fn rebuild_dm_secrets(&mut self, radio_private_key: Option<&ExpandedPrivateKey>) {
        self.contact_dm_secrets_by_key.clear();
        let Some(priv_key) = radio_private_key else {
            return;
        };
        let x25519_secret = priv_key.x25519_secret();
        for (&ed, peer) in &self.contact_x25519_by_key {
            if let Ok(shared) = x25519_diffie_hellman(&x25519_secret, peer) {
                self.contact_dm_secrets_by_key.insert(ed, shared);
            }
        }
    }

    pub(crate) fn set_known_regions(
        &mut self,
        regions: Vec<String>,
    ) -> (Vec<(String, [u8; 16])>, BTreeSet<String>) {
        let mut next = Vec::new();
        let mut seen = BTreeSet::new();
        for name in regions {
            let trimmed = name.trim();
            if trimmed.is_empty() || !seen.insert(trimmed.to_owned()) {
                continue;
            }
            if let Some(key) = derive_scope_key(trimmed) {
                next.push((trimmed.to_owned(), key));
            }
        }
        let prev_names: BTreeSet<String> = self
            .scope_key_cache
            .iter()
            .map(|(n, _)| n.clone())
            .collect();
        let added = next
            .iter()
            .filter(|(n, _)| !prev_names.contains(n))
            .cloned()
            .collect();
        let next_names: BTreeSet<String> = next.iter().map(|(n, _)| n.clone()).collect();
        let removed = prev_names.difference(&next_names).cloned().collect();
        self.scope_key_cache = next;
        (added, removed)
    }

    pub(crate) fn decrypt_channel_payload(
        &self,
        payload_type: PayloadType,
        packet_payload: &[u8],
    ) -> Option<(UuidBytes, String, DecodedChannelPayload)> {
        if packet_payload.len() < MIN_CHANNEL_RX_PAYLOAD_LEN {
            return None;
        }
        let (wire_hash, encrypted) = (packet_payload[0], &packet_payload[1..]);
        self.channel_ids_by_hash
            .get(&wire_hash)?
            .iter()
            .copied()
            .find_map(|cid| {
                let decoded = try_decrypt_channel_with_secret(
                    payload_type,
                    encrypted,
                    self.channel_secrets.get(&cid)?,
                )?;
                Some((
                    cid,
                    self.channel_names
                        .get(&cid)
                        .cloned()
                        .unwrap_or_else(|| String::from("Channel")),
                    decoded,
                ))
            })
    }
}

fn read_group_datagram(pt: &[u8]) -> Option<(u16, Vec<u8>)> {
    Some((
        read_u16_le_at(pt, 0)?,
        pt.get(3..)?.get(..usize::from(*pt.get(2)?))?.to_vec(),
    ))
}

fn try_decrypt_channel_with_secret(
    payload_type: PayloadType,
    encrypted: &[u8],
    secret: &ChannelSecret,
) -> Option<DecodedChannelPayload> {
    match payload_type {
        PayloadType::GroupText => {
            decrypt_channel(encrypted, secret)
                .ok()
                .map(|pt| DecodedChannelPayload::GroupText {
                    sender_timestamp: pt.timestamp_secs,
                    text: pt.text,
                })
        }
        PayloadType::GroupData => decrypt_channel_plaintext(encrypted, secret)
            .ok()
            .and_then(|p| read_group_datagram(&p))
            .map(|(data_type, data)| DecodedChannelPayload::GroupData { data_type, data }),
        _ => None,
    }
}

enum MessageRegionTarget {
    Datagram {
        dedup_key: String,
        received_at: f64,
        region_scope: Option<String>,
        region_scope_matches: Vec<String>,
    },
    Channel(ChannelMessageRegionUpdate),
    Direct(DmMessageRegionUpdate),
}

fn recompute_entry_region_update(
    entry: &RxLogEntryDto,
    added: &[(String, [u8; 16])],
    removed: &BTreeSet<String>,
    channel_secrets: &BTreeMap<UuidBytes, [u8; 16]>,
) -> Option<(RxLogRegionUpdate, Option<MessageRegionTarget>)> {
    let route_type = u8::try_from(entry.route_type)
        .ok()
        .and_then(RouteType::from_byte)
        .filter(|r| r.is_flood())?;
    let payload_type_bits = u8::try_from(entry.payload_type).ok()?;
    let expected_code0 = entry
        .transport_code
        .as_deref()
        .and_then(|tc| read_u16_le_at(tc, 0))
        .filter(|&c| c != 0)?;

    let mut region_scope_matches: Vec<String> = entry
        .region_scope_matches
        .iter()
        .filter(|name| !removed.contains(*name))
        .cloned()
        .collect();
    if !added.is_empty() {
        region_scope_matches.extend(match_regions(
            added,
            expected_code0,
            payload_type_bits,
            &entry.packet_payload,
        ));
        region_scope_matches.sort_unstable();
        region_scope_matches.dedup();
    }
    let region_scope = (region_scope_matches.len() == 1).then(|| region_scope_matches[0].clone());
    if entry.region_scope == region_scope && entry.region_scope_matches == region_scope_matches {
        return None;
    }
    let rx_update = RxLogRegionUpdate {
        id: entry.id,
        region_scope: region_scope.clone(),
        region_scope_matches: region_scope_matches.clone(),
    };
    if route_type != RouteType::TcFlood {
        return Some((rx_update, None));
    }
    let target = if entry.sender_timestamp.is_none()
        && entry.payload_type == i64::from(PayloadType::GroupData.as_byte())
        && let Some(channel_id) = entry.channel_id
        && let (Some(dt), Some(data)) = (entry.datagram_data_type, entry.datagram_data.as_deref())
        && let Some(secret) = channel_secrets.get(&channel_id)
    {
        let dedup_key = channel_datagram_dedup_key(secret, dt, data);
        Some(MessageRegionTarget::Datagram {
            dedup_key,
            received_at: entry.received_at,
            region_scope,
            region_scope_matches,
        })
    } else if let Some(sender_ts) = entry
        .sender_timestamp
        .and_then(|raw| u32::try_from(raw).ok())
    {
        if let Some(channel_id) = entry.channel_id {
            Some(MessageRegionTarget::Channel(ChannelMessageRegionUpdate {
                channel_id,
                sender_timestamp: sender_ts,
                region_scope,
                region_scope_matches,
            }))
        } else if entry.payload_type == i64::from(PayloadType::TextMessage.as_byte())
            && let Some(&sender_prefix_byte) = entry.packet_payload.get(1)
        {
            Some(MessageRegionTarget::Direct(DmMessageRegionUpdate {
                sender_prefix_byte,
                sender_timestamp: sender_ts,
                region_scope,
                region_scope_matches,
            }))
        } else {
            None
        }
    } else {
        None
    };
    Some((rx_update, target))
}

impl AppEngine {
    pub(crate) fn seed_rx_log_caches(&mut self, radio_id: RadioId) -> AppRes {
        let slots = self.store.fetch_persisted_channel_slots(radio_id.0)?;
        let contact_keys = self.store.fetch_contact_public_keys_by_prefix(radio_id.0)?;
        let known_regions = self
            .store
            .fetch_device_by_radio_id(radio_id.0)?
            .map(|d| d.known_regions)
            .unwrap_or_default();
        if let Some(a) = self.active.as_mut() {
            a.rx_log.set_channels_from_slots(&slots);
            a.rx_log
                .set_contact_keys_from_raw(contact_keys, a.radio_private_key.as_ref());
            let _ = a.rx_log.set_known_regions(known_regions);
        }
        Ok(())
    }

    pub(crate) fn refresh_rx_log_channels_and_reprocess(
        &mut self,
        radio_id: RadioId,
        updated_slots: &[PersistedChannelSlot],
        fx: &mut Fx,
    ) -> AppRes {
        let Some(active) = self.active.as_mut() else {
            return Ok(());
        };
        active.rx_log.set_channels_from_slots(updated_slots);
        if active.rx_log.channel_secrets.is_empty() {
            return Ok(());
        }
        let mut entries = self
            .store
            .fetch_entries_by_decrypt_status(radio_id.0, DECRYPT_STATUS_NO_MATCHING_KEY)?;
        entries.extend(
            self.store
                .fetch_undecoded_entries_by_decrypt_status(radio_id.0, DECRYPT_STATUS_SUCCESS)?
                .into_iter()
                .filter(|e| channel_payload_type(e.payload_type).is_some()),
        );
        if entries.is_empty() {
            return Ok(());
        }
        let (mut updates, mut reprocessed) = (Vec::new(), Vec::new());
        if let Some(active) = self.active.as_ref() {
            for entry in entries {
                let Some(pt) = channel_payload_type(entry.payload_type) else {
                    continue;
                };
                if let RxLogDecryptOutcome::Channel {
                    channel_id,
                    channel_name,
                    decoded,
                } = active
                    .rx_log
                    .classify_and_decrypt(pt, &entry.packet_payload, None, None)
                {
                    let was_unmatched = entry.decrypt_status == DECRYPT_STATUS_NO_MATCHING_KEY;
                    let sender_timestamp = decoded.sender_timestamp();
                    let (decoded_text, datagram_data_type, datagram_data) =
                        decoded.decoded_fields();
                    let meta = was_unmatched.then(|| RxRepeatMeta::from_entry(&entry));
                    updates.push(RxLogDecryptionUpdate {
                        id: entry.id,
                        channel_id: Some(channel_id),
                        channel_name: Some(channel_name),
                        sender_timestamp,
                        decoded_text,
                        datagram_data_type,
                        datagram_data,
                    });
                    if let Some(meta) = meta {
                        reprocessed.push((meta, channel_id, decoded));
                    }
                }
            }
        }
        if !updates.is_empty() {
            self.store.batch_update_rx_log_decryption(&updates)?;
            fx.push(EngineEffect::Dirty(crate::types::DirtyScopes::RX_LOG));
            for (meta, ch_id, decoded) in reprocessed {
                self.process_rx_entry_for_repeats(radio_id, &meta, ch_id, &decoded, fx)?;
            }
        }
        Ok(())
    }

    pub(crate) fn refresh_rx_log_contacts_and_reprocess(
        &mut self,
        radio_id: RadioId,
        fx: &mut Fx,
    ) -> AppRes {
        let raw_keys = self.store.fetch_contact_public_keys_by_prefix(radio_id.0)?;
        let added = self.active.as_mut().is_some_and(|a| {
            a.rx_log
                .set_contact_keys_from_raw(raw_keys, a.radio_private_key.as_ref())
        });
        if !added {
            return Ok(());
        }
        self.reprocess_dm_rx_log_entries(radio_id, fx)
    }

    pub(crate) fn reprocess_dm_rx_log_entries(&mut self, radio_id: RadioId, fx: &mut Fx) -> AppRes {
        if !self
            .active
            .as_ref()
            .is_some_and(|a| a.radio_private_key.is_some())
        {
            return Ok(());
        }
        let mut entries = self
            .store
            .fetch_entries_by_decrypt_status(radio_id.0, DECRYPT_STATUS_DM_NO_MATCHING_KEY)?;
        entries.extend(
            self.store
                .fetch_undecoded_entries_by_decrypt_status(radio_id.0, DECRYPT_STATUS_SUCCESS)?
                .into_iter()
                .filter(|e| e.payload_type == i64::from(PayloadType::TextMessage.as_byte())),
        );
        let updates: Vec<_> = self
            .active
            .as_ref()
            .map(|active| {
                entries
                    .into_iter()
                    .filter_map(|e| {
                        match active.rx_log.classify_and_decrypt(
                            PayloadType::TextMessage,
                            &e.packet_payload,
                            active.public_key,
                            active.radio_private_key.as_ref(),
                        ) {
                            RxLogDecryptOutcome::DirectMessage {
                                sender_timestamp,
                                text,
                            } => Some(RxLogDecryptionUpdate {
                                id: e.id,
                                channel_id: None,
                                channel_name: None,
                                sender_timestamp: Some(sender_timestamp),
                                decoded_text: text,
                                datagram_data_type: None,
                                datagram_data: None,
                            }),
                            _ => None,
                        }
                    })
                    .collect()
            })
            .unwrap_or_default();
        if !updates.is_empty() {
            self.store.batch_update_rx_log_decryption(&updates)?;
            fx.push(EngineEffect::Dirty(crate::types::DirtyScopes::RX_LOG));
        }
        Ok(())
    }

    pub(crate) fn handle_update_known_regions(
        &mut self,
        regions: Vec<String>,
        effects: &mut Fx,
    ) -> Result<(), AppEngineError> {
        let (radio_id, added, removed) = {
            let Some(active) = self.active.as_mut() else {
                return Ok(());
            };
            let (added, removed) = active.rx_log.set_known_regions(regions);
            let Some(rid) = active.radio_id else {
                return Ok(());
            };
            (rid, added, removed)
        };
        if added.is_empty() && removed.is_empty() {
            return Ok(());
        }
        let entries = self
            .store
            .fetch_entries_with_transport_code(radio_id.0, RX_LOG_KEEP_COUNT)?;
        let mut channel_secrets: BTreeMap<UuidBytes, [u8; 16]> = self
            .store
            .fetch_channels(radio_id.0)?
            .into_iter()
            .filter_map(|ch| {
                let secret = <[u8; 16]>::try_from(canonical_channel_secret(&ch.secret)).ok()?;
                Some((ch.id, secret))
            })
            .collect();
        if let Some(active) = self.active.as_ref() {
            for (&cid, secret) in &active.rx_log.channel_secrets {
                if let Ok(bytes) = <[u8; 16]>::try_from(secret.as_slice()) {
                    channel_secrets.insert(cid, bytes);
                }
            }
        }
        let (mut rx_updates, mut datagram_updates, mut channel_updates, mut dm_updates) = (
            Vec::new(),
            BTreeMap::<String, (f64, Option<String>, Vec<String>)>::new(),
            Vec::new(),
            Vec::new(),
        );

        for entry in &entries {
            let Some((rx_update, target)) =
                recompute_entry_region_update(entry, &added, &removed, &channel_secrets)
            else {
                continue;
            };
            rx_updates.push(rx_update);
            match target {
                Some(MessageRegionTarget::Datagram {
                    dedup_key,
                    received_at,
                    region_scope,
                    region_scope_matches,
                }) => {
                    let should_replace = datagram_updates
                        .get(&dedup_key)
                        .is_none_or(|(prev_at, _, _)| received_at < *prev_at);
                    if should_replace {
                        datagram_updates
                            .insert(dedup_key, (received_at, region_scope, region_scope_matches));
                    }
                }
                Some(MessageRegionTarget::Channel(u)) => channel_updates.push(u),
                Some(MessageRegionTarget::Direct(u)) => dm_updates.push(u),
                None => {}
            }
        }

        if !rx_updates.is_empty() {
            self.store.batch_update_rx_log_region(&rx_updates)?;
        }
        let mut touched: BTreeSet<UuidBytes> = BTreeSet::new();
        if !datagram_updates.is_empty() {
            let mut msg_updates = Vec::with_capacity(datagram_updates.len());
            for (dedup_key, (_, region_scope, region_scope_matches)) in datagram_updates {
                if let Some(msg) = self
                    .store
                    .fetch_message_by_dedup_key(&dedup_key, radio_id.0)?
                {
                    touched.insert(msg.id);
                    msg_updates.push((msg.id, region_scope, region_scope_matches));
                }
            }
            if !msg_updates.is_empty() {
                self.store.batch_update_message_regions(&msg_updates)?;
            }
        }
        if !channel_updates.is_empty() {
            touched.extend(
                self.store
                    .batch_update_channel_message_region(radio_id.0, &channel_updates)?,
            );
        }
        if !dm_updates.is_empty() {
            touched.extend(
                self.store
                    .batch_update_dm_message_region(radio_id.0, &dm_updates)?,
            );
        }
        if !touched.is_empty() {
            effects.push(EngineEffect::Push(
                crate::types::PushEvent::MessagesRegionUpdated(touched.into_iter().collect()),
            ));
        }
        Ok(())
    }

    pub(crate) fn handle_inbound_rx_log_data(
        &mut self,
        parsed: &ParsedRxLogData,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some(active) = self.active.as_ref() else {
            return Ok(());
        };
        if active.erase_in_progress || active.is_retiring() {
            return Ok(());
        }
        let Some(radio_id) = active.radio_id else {
            return Ok(());
        };
        let packet_hash = encode_hex_lower(&parsed.packet_hash());
        let (
            channel_id,
            channel_name,
            sender_timestamp,
            decrypt_status,
            decoded_channel,
            dm_decoded_text,
        ) = match active.rx_log.classify_and_decrypt(
            parsed.payload_type,
            &parsed.packet_payload,
            active.public_key,
            active.radio_private_key.as_ref(),
        ) {
            RxLogDecryptOutcome::Channel {
                channel_id,
                channel_name,
                decoded,
            } => (
                Some(channel_id),
                Some(channel_name),
                decoded.sender_timestamp(),
                DECRYPT_STATUS_SUCCESS,
                Some((channel_id, decoded)),
                None,
            ),
            RxLogDecryptOutcome::ChannelNoKey => {
                (None, None, None, DECRYPT_STATUS_NO_MATCHING_KEY, None, None)
            }
            RxLogDecryptOutcome::DirectMessage {
                sender_timestamp,
                text,
            } => (
                None,
                None,
                Some(sender_timestamp),
                DECRYPT_STATUS_SUCCESS,
                None,
                text,
            ),
            RxLogDecryptOutcome::DirectMessageNoKey => (
                None,
                None,
                None,
                DECRYPT_STATUS_DM_NO_MATCHING_KEY,
                None,
                None,
            ),
            RxLogDecryptOutcome::NotApplicable => {
                (None, None, None, DECRYPT_STATUS_NOT_APPLICABLE, None, None)
            }
        };
        let (region_scope, region_scope_matches) = resolve_flood_region(
            parsed.route_type,
            parsed.transport_code.as_ref().map(|c| c.as_slice()),
            parsed.payload_type.as_byte(),
            &parsed.packet_payload,
            &active.rx_log.scope_key_cache,
        );
        if parsed.payload_type == PayloadType::Advert
            && parsed.route_type.is_flood()
            && let Some((pubkey, advert_ts)) = verify_advert_signature(&parsed.packet_payload)
            && active.public_key.is_none_or(|self_pk| self_pk.0 != *pubkey)
            && let Some(decoded) = decode_path_len(parsed.path_length_byte())
        {
            self.store.set_inbound_hop_count(
                radio_id.0,
                pubkey,
                i64::from(decoded.hop_count),
                Some(advert_ts),
            )?;
        }
        let (decoded_text, datagram_data_type, datagram_data) = decoded_channel
            .as_ref()
            .map_or((dm_decoded_text, None, None), |(_, d)| d.decoded_fields());
        let raw_path_bytes = parsed.raw_path_bytes();
        let summary = meshcore::parse_rx_log_packet_summary_for_entry(
            Some(parsed.route_type),
            parsed.payload_type.as_byte(),
            parsed.path_length_byte(),
            &raw_path_bytes,
            &parsed.packet_payload,
        );
        let entry = RxLogEntryDto {
            id: mc1_store::codec::uuid_v4::new_uuid_v4()?,
            radio_id: radio_id.0,
            received_at: f64::from(clock.unix.0),
            snr: parsed.snr(),
            rssi: parsed.rssi.map(i64::from),
            route_type: i64::from(parsed.route_type.as_byte()),
            payload_type: i64::from(parsed.payload_type.as_byte()),
            payload_version: i64::from(parsed.payload_version),
            transport_code: parsed.transport_code.map(|tc| tc.to_vec()),
            path_length: i64::from(parsed.path_length_byte()),
            path_nodes: raw_path_bytes,
            packet_payload: parsed.packet_payload.clone(),
            raw_payload: parsed.raw_payload.clone(),
            packet_hash,
            channel_id,
            channel_name,
            decrypt_status,
            from_contact_name: None,
            to_contact_name: None,
            sender_timestamp: sender_timestamp.map(i64::from),
            region_scope,
            region_scope_matches,
            payload_type_bits: i64::from(parsed.payload_type.as_byte()),
            decoded_text,
            datagram_data_type,
            datagram_data,
            summary,
        };
        let outgoing_dm_recipient_hash = (parsed.payload_type == PayloadType::TextMessage
            && parsed.packet_payload.len() >= DM_ADDR_PREFIX_LEN
            && self
                .active
                .as_ref()
                .and_then(|a| a.public_key)
                .is_some_and(|self_pk| self_pk.0[0] == parsed.packet_payload[1]))
        .then(|| parsed.packet_payload[0]);
        let repeat_meta = (decoded_channel.is_some() || outgoing_dm_recipient_hash.is_some())
            .then(|| RxRepeatMeta::from_entry(&entry));
        self.store.save_rx_log_entry(entry.clone())?;
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::RxLogEntryRecorded {
                entry: Box::new(entry),
            },
        ));
        if let (Some((ch_id, decoded)), Some(meta)) = (decoded_channel, repeat_meta.as_ref()) {
            self.process_rx_entry_for_repeats(radio_id, meta, ch_id, &decoded, fx)?;
        } else if let (Some(recipient_hash), Some(mut meta)) =
            (outgoing_dm_recipient_hash, repeat_meta)
            && let Some((msg_id, msg_ts)) = self
                .store
                .find_active_outgoing_dm(radio_id.0, recipient_hash)?
        {
            let path_len = match parsed.packet_path() {
                Some(meshcore::PacketPath::TraversedFloodHops { .. }) => {
                    let Ok(len) = u8::try_from(meta.path_length) else {
                        return Ok(());
                    };
                    len
                }
                _ => {
                    // Repeaters strip themselves from direct routes before forwarding.
                    meta.path_nodes.clear();
                    meshcore::INBOUND_DIRECT_PATH_LEN_SENTINEL
                }
            };
            self.admit_repeat_path_for_message(msg_id, msg_ts, true, &meta, path_len, None, fx)?;
        }
        Ok(())
    }

    fn process_rx_entry_for_repeats(
        &mut self,
        radio_id: RadioId,
        meta: &RxRepeatMeta,
        channel_id: UuidBytes,
        decoded: &DecodedChannelPayload,
        fx: &mut Fx,
    ) -> AppRes {
        let Ok(path_len) = u8::try_from(meta.path_length) else {
            return Ok(());
        };
        match decoded {
            DecodedChannelPayload::GroupText {
                sender_timestamp,
                text,
            } => {
                let (sender_opt, body) = parse_channel_sender_and_body(text);
                let is_self_sender = sender_opt.is_some_and(|sender_name| {
                    self.active.as_ref().is_some_and(|a| {
                        channel_sender_display_names_match(a.node_name(), sender_name)
                    })
                });
                if is_self_sender
                    && let Some(sent_msg) = self.store.find_sent_channel_message(
                        radio_id.0,
                        channel_id,
                        *sender_timestamp,
                        body,
                    )?
                {
                    return self.admit_repeat_path_for_message(
                        sent_msg.id,
                        sent_msg.timestamp,
                        true,
                        meta,
                        path_len,
                        None,
                        fx,
                    );
                }
                let Some(canonical_secret) = self.channel_canonical_secret(channel_id)? else {
                    return Ok(());
                };
                let key =
                    channel_text_dedup_key(&canonical_secret, *sender_timestamp, sender_opt, body);
                if let Some(inc_msg) = self.store.fetch_message_by_dedup_key(&key, radio_id.0)?
                    && inc_msg.direction == MESSAGE_DIRECTION_INCOMING
                {
                    self.admit_repeat_path_for_message(
                        inc_msg.id,
                        inc_msg.timestamp,
                        false,
                        meta,
                        path_len,
                        Some(&meta.canonical_ctx),
                        fx,
                    )?;
                }
            }
            DecodedChannelPayload::GroupData { data_type, data } => {
                let Some(canonical_secret) = self.channel_canonical_secret(channel_id)? else {
                    return Ok(());
                };
                let dedup_key = channel_datagram_dedup_key(&canonical_secret, *data_type, data);
                if let Some(msg) = self
                    .store
                    .fetch_message_by_dedup_key(&dedup_key, radio_id.0)?
                {
                    let is_outgoing = msg.direction == MESSAGE_DIRECTION_OUTGOING;
                    self.admit_repeat_path_for_message(
                        msg.id,
                        msg.timestamp,
                        is_outgoing,
                        meta,
                        path_len,
                        (!is_outgoing).then_some(&meta.canonical_ctx),
                        fx,
                    )?;
                }
            }
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    fn admit_repeat_path_for_message(
        &mut self,
        message_id: UuidBytes,
        message_timestamp: u32,
        is_outgoing: bool,
        meta: &RxRepeatMeta,
        path_len: u8,
        canonical_ctx: Option<&IncomingCanonicalContext>,
        fx: &mut Fx,
    ) -> AppRes {
        if is_outgoing {
            if let Some(count) = self.store.admit_sent_echo(
                message_id,
                message_timestamp,
                meta.received_at,
                &meta.path_nodes,
                path_len,
                meta.snr,
                meta.rssi,
                Some(meta.id),
            )? {
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::HeardRepeatRecorded { message_id, count },
                ));
            }
        } else {
            match self.store.admit_incoming_path(
                message_id,
                &meta.path_nodes,
                path_len,
                meta.snr,
                meta.rssi,
                meta.received_at,
                Some(meta.id),
                canonical_ctx,
            )? {
                IncomingPathAdmission::AdoptedCanonical => fx.push(EngineEffect::Push(
                    crate::types::PushEvent::MessagesRegionUpdated(vec![message_id]),
                )),
                IncomingPathAdmission::RecordedExtra(count) => fx.push(EngineEffect::Push(
                    crate::types::PushEvent::HeardRepeatRecorded { message_id, count },
                )),
                IncomingPathAdmission::MissingParent | IncomingPathAdmission::Unchanged => {}
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use meshcore::decode_hex;

    #[test]
    fn group_datagram_and_rx_hash_match_protocol_vectors() {
        let edge: serde_json::Value = serde_json::from_str(include_str!(
            "../../../fixtures/crypto/crypto_edge_vectors.json"
        ))
        .unwrap();
        for v in edge["groupDatagram"].as_array().unwrap() {
            let pt = decode_hex(v["plaintextHex"].as_str().unwrap()).unwrap();
            let got = read_group_datagram(&pt);
            match v["expectedDataType"].as_u64() {
                None => assert_eq!(got, None),
                Some(dt) => {
                    let (got_dt, got_data) = got.unwrap();
                    assert_eq!(u64::from(got_dt), dt);
                    assert_eq!(
                        encode_hex_lower(&got_data),
                        v["expectedDataHex"].as_str().unwrap()
                    );
                }
            }
        }
        let root: serde_json::Value = serde_json::from_str(include_str!(
            "../../../fixtures/protocol/protocol_vectors.json"
        ))
        .unwrap();
        let rx = &root["rxLog"];
        let payload = decode_hex(rx["packetPayloadHex"].as_str().unwrap()).unwrap();
        let pt_bits = rx["payloadType"].as_u64().unwrap() as u8;
        let path_len = rx["pathLength"].as_u64().unwrap() as u8;
        let parsed = meshcore::parse_rx_log(
            None,
            None,
            &decode_hex(rx["rawHex"].as_str().unwrap()).unwrap(),
        )
        .unwrap();
        assert_eq!(
            parsed.packet_hash(),
            meshcore::calculate_packet_hash(pt_bits, path_len, &payload)
        );
        assert_ne!(
            meshcore::calculate_packet_hash(PayloadType::Trace.as_byte(), 1, &payload),
            meshcore::calculate_packet_hash(PayloadType::Trace.as_byte(), 2, &payload)
        );
    }

    #[test]
    fn status4_migrated_rx_log_redecode_backfills_text_skips_populated_group_data_and_avoids_repeat_double_count()
     {
        use mc1_codecs::ChannelSlotIndex;
        use mc1_store::backup::dto::{DeviceDto, MessageDto, MessageStatus};
        use mc1_store::db::{SqliteStore, StoragePaths};
        use std::sync::Arc;

        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut engine = AppEngine::new(Arc::clone(&store));

        let fx_json: serde_json::Value = serde_json::from_str(include_str!(
            "../../../fixtures/engine/rx_log_decrypt_batch_region.json"
        ))
        .unwrap();
        let p = &fx_json["payload"];
        let edge_json: serde_json::Value = serde_json::from_str(include_str!(
            "../../../fixtures/crypto/crypto_edge_vectors.json"
        ))
        .unwrap();
        let div = &edge_json["invalidUtf8AndEmptyDivergence"];

        let rec_key: [u8; 64] = decode_hex(p["recipientExpandedKeyHex"].as_str().unwrap())
            .unwrap()
            .try_into()
            .unwrap();
        let sender_pk: [u8; 32] = decode_hex(p["senderEd25519PubKeyHex"].as_str().unwrap())
            .unwrap()
            .try_into()
            .unwrap();
        let ch_secret_bytes: [u8; 16] = decode_hex(p["channelSecretHex"].as_str().unwrap())
            .unwrap()
            .try_into()
            .unwrap();
        let ch_payload = decode_hex("8a791a08f9a25a6bd6da77514bb6d432af257a").unwrap();
        let dm_payload = decode_hex(p["dmPayloadHex"].as_str().unwrap()).unwrap();

        let gd_secret_bytes: [u8; 16] = decode_hex(div["channelSecretHex"].as_str().unwrap())
            .unwrap()
            .try_into()
            .unwrap();
        let gd_payload = decode_hex("1183bc2fa517a006166e41f978120f58353aff").unwrap();

        let rid = RadioId([0x41; 16]);
        let mut self_pk = [0u8; 32];
        self_pk[0] = dm_payload[0];
        store
            .save_device(&DeviceDto {
                radio_id: rid.0,
                public_key: self_pk.to_vec(),
                node_name: "RxNode".to_owned(),
                firmware_version: 14,
                firmware_version_string: "1.19.0".to_owned(),
                manufacturer_name: "M".to_owned(),
                build_date: "2026".to_owned(),
                max_contacts: 100,
                max_channels: 8,
                frequency: 915_000,
                bandwidth: 250_000,
                spreading_factor: 10,
                coding_rate: 5,
                tx_power: 20,
                max_tx_power: 22,
                latitude: 0.0,
                longitude: 0.0,
                ble_pin: 0,
                client_repeat: false,
                path_hash_mode: 0,
                default_flood_scope_name: None,
                pre_repeat_frequency: None,
                pre_repeat_bandwidth: None,
                pre_repeat_spreading_factor: None,
                pre_repeat_coding_rate: None,
                manual_add_contacts: false,
                auto_add_config: 0,
                auto_add_max_hops: 0,
                multi_acks: 0,
                telemetry_mode_base: 0,
                telemetry_mode_loc: 0,
                telemetry_mode_env: 0,
                advert_location_policy: 0,
                last_connected: 1_000.0,
                last_contact_sync: 0,
                ocv_preset: None,
                applied_radio_preset_id: None,
                custom_ocv_array_string: None,
                endpoints: Vec::new(),
                pairing_state: mc1_store::backup::dto::PairingState::Paired,
                known_regions: Vec::new(),
            })
            .unwrap();
        store
            .save_contact_from_frame(
                rid.0,
                &meshcore::MeshContact {
                    public_key: sender_pk,
                    contact_type: meshcore::ContactType::Chat,
                    flags: meshcore::ContactFlags(0),
                    out_path: meshcore::MeshPath::flood(),
                    advertised_name: "Sender".to_owned(),
                    last_advertisement_secs: 0,
                    latitude_e6: 0,
                    longitude_e6: 0,
                    last_modified_secs: 0,
                },
            )
            .unwrap();

        let slots = store
            .apply_channel_batch_sync_plan(
                rid.0,
                &mc1_store::channel_slots::ChannelBatchSyncPlan {
                    upserts: vec![
                        mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                            slot: ChannelSlotIndex(1),
                            name: "Ops".to_owned(),
                            secret: Secret::new(ch_secret_bytes),
                        },
                        mc1_store::channel_slots::ChannelSlotUpsert::InsertNew {
                            slot: ChannelSlotIndex(2),
                            name: "Data".to_owned(),
                            secret: Secret::new(gd_secret_bytes),
                        },
                    ],
                    deletions: Vec::new(),
                    message_wipes: Vec::new(),
                    occupant_changed_slots: BTreeSet::new(),
                },
            )
            .unwrap();
        let ops_ch_id = slots
            .iter()
            .find(|s| s.slot == ChannelSlotIndex(1))
            .unwrap()
            .id
            .0;

        let ch_pt = decrypt_channel(&ch_payload[1..], &ChannelSecret::from_16(ch_secret_bytes))
            .expect("fixture channel payload must decrypt");
        let (sender_name, body) = parse_channel_sender_and_body(&ch_pt.text);
        let dedup =
            channel_text_dedup_key(&ch_secret_bytes, ch_pt.timestamp_secs, sender_name, body);
        let msg_id = [0x50; 16];
        store
            .save_message(&MessageDto {
                ack_code: None,
                admitted_seq: 0,
                channel_id: Some(ops_ch_id),
                contact_id: None,
                contains_self_mention: false,
                created_at: 1_000.0,
                deduplication_key: Some(dedup),
                direction: MESSAGE_DIRECTION_INCOMING,
                failure_seen: false,
                has_inline_media: false,
                has_wire_send_time: true,
                heard_repeats: 0,
                id: msg_id,
                link_preview_fetched: false,
                link_preview_icon_data: None,
                link_preview_image_data: None,
                link_preview_title: None,
                link_preview_url: None,
                max_retry_attempts: 0,
                media_blob: None,
                mention_seen: false,
                path_length: 1,
                path_nodes: Some(vec![0x99]),
                payload_kind: mc1_store::backup::dto::MessagePayloadKind::Text,
                radio_id: rid.0,
                reaction_summary: None,
                region_scope: None,
                region_scope_matches: Vec::new(),
                reply_to_id: None,
                retry_attempt: 0,
                round_trip_time: None,
                route_type: None,
                rssi: None,
                send_count: 1,
                sender_key_prefix: None,
                sender_node_name: sender_name.map(str::to_owned),
                sender_timestamp: Some(ch_pt.timestamp_secs),
                snr: None,
                sort_date: 1_000.0,
                status: MessageStatus::Received,
                text: body.to_owned(),
                text_type: 0,
                timestamp: ch_pt.timestamp_secs,
                timestamp_corrected: false,
                transport_raw_value: None,
            })
            .unwrap();

        let mk_rx = |id_byte: u8,
                     recv_at: f64,
                     pt: PayloadType,
                     status: i64,
                     path: Vec<u8>,
                     payload: Vec<u8>,
                     datagram_data: Option<Vec<u8>>| RxLogEntryDto {
            id: [id_byte; 16],
            radio_id: rid.0,
            received_at: recv_at,
            snr: Some(6.0),
            rssi: Some(-80),
            route_type: i64::from(RouteType::Flood.as_byte()),
            payload_type: i64::from(pt.as_byte()),
            payload_version: 0,
            transport_code: None,
            path_length: path.len() as i64,
            path_nodes: path,
            packet_hash: format!("hash-{id_byte}"),
            raw_payload: payload.clone(),
            packet_payload: payload,
            channel_id: None,
            channel_name: None,
            decrypt_status: status,
            from_contact_name: None,
            to_contact_name: None,
            sender_timestamp: None,
            region_scope: None,
            region_scope_matches: Vec::new(),
            payload_type_bits: i64::from(pt.as_byte()),
            decoded_text: None,
            datagram_data_type: datagram_data.as_ref().map(|_| 1027),
            datagram_data,
            summary: Default::default(),
        };

        store
            .save_rx_log_entry(mk_rx(
                0x61,
                1_001.0,
                PayloadType::GroupText,
                DECRYPT_STATUS_NO_MATCHING_KEY,
                vec![0xAA],
                ch_payload.clone(),
                None,
            ))
            .unwrap();
        store
            .save_rx_log_entry(mk_rx(
                0x62,
                1_002.0,
                PayloadType::GroupText,
                DECRYPT_STATUS_SUCCESS,
                vec![0xBB],
                ch_payload,
                None,
            ))
            .unwrap();
        store
            .save_rx_log_entry(mk_rx(
                0x63,
                1_003.0,
                PayloadType::GroupData,
                DECRYPT_STATUS_SUCCESS,
                vec![0xCC],
                gd_payload.clone(),
                Some(vec![0xCA, 0xFE]),
            ))
            .unwrap();
        store
            .save_rx_log_entry(mk_rx(
                0x64,
                1_004.0,
                PayloadType::GroupData,
                DECRYPT_STATUS_SUCCESS,
                vec![0xDD],
                gd_payload,
                None,
            ))
            .unwrap();
        store
            .save_rx_log_entry(mk_rx(
                0x65,
                1_005.0,
                PayloadType::TextMessage,
                DECRYPT_STATUS_SUCCESS,
                vec![],
                dm_payload,
                None,
            ))
            .unwrap();

        let _ = engine
            .step(
                crate::types::EngineInput::TransportConnected {
                    endpoint: None,
                    utc_offset_secs: None,
                },
                EngineClock {
                    monotonic: mc1_codecs::MonotonicMillis(0),
                    unix: mc1_codecs::UnixSeconds(1_700_000_000),
                },
            )
            .unwrap();
        let active = engine.active.as_mut().unwrap();
        active.radio_id = Some(rid);
        active.public_key = Some(PublicKey(self_pk));
        active.radio_private_key = Some(ExpandedPrivateKey::from_slice(&rec_key).unwrap());

        let mut fx = Vec::new();
        engine
            .refresh_rx_log_channels_and_reprocess(rid, &slots, &mut fx)
            .unwrap();
        engine
            .refresh_rx_log_contacts_and_reprocess(rid, &mut fx)
            .unwrap();

        let rows = store.fetch_rx_log_entries(rid.0, 10).unwrap();
        let by_id = |b: u8| rows.iter().find(|r| r.id == [b; 16]).unwrap();

        assert_eq!(by_id(0x61).decrypt_status, DECRYPT_STATUS_SUCCESS);
        assert_eq!(
            by_id(0x61).decoded_text.as_deref(),
            Some(ch_pt.text.as_str())
        );

        assert_eq!(by_id(0x62).decrypt_status, DECRYPT_STATUS_SUCCESS);
        assert_eq!(
            by_id(0x62).decoded_text.as_deref(),
            Some(ch_pt.text.as_str())
        );

        assert_eq!(
            by_id(0x63).datagram_data.as_deref(),
            Some([0xCA, 0xFE].as_slice()),
            "already-populated status-4 GroupData row must not be re-decoded"
        );
        assert_eq!(by_id(0x63).decoded_text, None);

        assert_eq!(by_id(0x64).datagram_data_type, Some(1027));
        assert_eq!(
            by_id(0x64).datagram_data.as_deref(),
            Some([0xCA, 0xFE, 0xBA].as_slice()),
            "status-4 GroupData row missing datagram_data must backfill"
        );

        assert_eq!(by_id(0x65).decrypt_status, DECRYPT_STATUS_SUCCESS);
        assert!(
            by_id(0x65)
                .decoded_text
                .as_deref()
                .is_some_and(|t| !t.is_empty()),
            "migrated status-4 DM row must backfill decoded_text"
        );

        let repeats = store.fetch_message_repeats(msg_id).unwrap();
        assert_eq!(repeats.len(), 1);
        assert_eq!(repeats[0].path_nodes, vec![0xAA]);

        let mut fx_second = Vec::new();
        engine
            .refresh_rx_log_channels_and_reprocess(rid, &slots, &mut fx_second)
            .unwrap();
        engine
            .refresh_rx_log_contacts_and_reprocess(rid, &mut fx_second)
            .unwrap();
        assert!(
            fx_second.is_empty(),
            "subsequent reprocess must be a no-op once status-4 rows are populated"
        );
    }
}
