use crate::backup::dto::{
    ContactDto, DmDeliveryStatus, MessageDto, MessagePayloadKind, MessageRepeatDto, MessageStatus,
    ReactionDto, ReactionStatus,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::codec::uuid_v5::{
    derive_message_id, derive_message_repeat_id, ms_to_unix_secs_floor, outgoing_message_dedup_key,
};
use crate::db::{
    SqliteStore, SyncEntityKind, blob_prefix_upper_bound, opt_blob_sha256, query_all, query_exists,
    query_opt, sql_placeholders,
};
use crate::error::StorageError;
use crate::store::{
    CHUNK_BIND_LIMIT, PendingSendDestination, PendingSendDto, PendingSendTarget, TextRulesKind,
    TextRulesPreference, blob_uuid,
    channels::{mark_channel_read_tx, recompute_channel_conversation_stats_tx},
    check_opt_finite, clamp_sql_limit,
    contacts::{
        mark_contact_read_tx, query_contact_without_avatar_by_id_conn,
        recompute_contact_conversation_stats_tx,
    },
    next_admitted_seq_tx, opt_blob_uuid,
    reactions::{
        ReactionAdmission, admit_reaction_tx, fetch_failed_unseen_channel_reactions_tx,
        fetch_failed_unseen_dm_reactions_tx, mark_failed_reactions_seen_for_channel_tx,
        mark_failed_reactions_seen_for_contact_tx, recompute_message_reaction_summary_tx,
        reconcile_pending_reactions_for_message_tx,
    },
    rooms::fetch_failed_room_membership_ids_tx,
    sync_meta::{is_tombstoned_conn, record_tombstone_tx, upsert_media_blob_tx, wall_clock_now_ms},
    text_rules::{TextRuleEvaluation, evaluate_and_record_text_rule_tx, has_recently_blocked_tx},
};
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport,
    classify_channel_datagram_for_transport, has_inline_media_text, is_mco_image_channel_data_text,
    is_mco_image_text, parse_channel_mesh_seq, prose_excluding_sequences,
};
use mc1_codecs::reactions::{
    ChannelReactionTarget, ParsedReaction, generate_message_hash, is_reaction_text,
};
use mc1_codecs::{
    channel_datagram_dedup_key, channel_text_dedup_key, direct_message_dedup_key, format_uuid_upper,
};
use meshcore::{encode_hex_lower, encode_hex_upper};
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params, types::Value};
use sha2::{Digest, Sha256};
use std::borrow::Cow;
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::io::{self, ErrorKind};

pub const MESSAGE_DIRECTION_INCOMING: i64 = 0;
pub const MESSAGE_DIRECTION_OUTGOING: i64 = 1;

#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) const MESSAGE_INSERT_COLS: &str = concat!(
    "admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms, ",
    "direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, ",
    "rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, ",
    "round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ",
    "deduplication_key, link_preview_url, link_preview_title, ",
    "contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, ",
    "reaction_summary, route_type_raw_value, ",
    "region_scope, region_scope_matches_json, transport_raw_value, payload_kind, media_sha256, ",
    "has_wire_send_time, has_inline_media, searchable_text_override"
);

macro_rules! message_select_cols {
    ($extra:literal, $tail:literal) => {
        concat!(
            "SELECT admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms, ",
            "direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, ",
            "rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, ",
            "round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ",
            "deduplication_key, link_preview_url, link_preview_title, ",
            "contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, ",
            "reaction_summary, route_type_raw_value, ",
            "region_scope, region_scope_matches_json, transport_raw_value, payload_kind, ",
            "(SELECT mb.data FROM media_blobs mb WHERE mb.sha256 = messages.media_sha256), ",
            "has_wire_send_time, has_inline_media",
            $extra,
            ", media_sha256, updated_at_ms",
            " FROM messages ",
            $tail
        )
    };
}

macro_rules! message_select_no_preview {
    ($tail:literal) => {
        $crate::store::messages::message_select_cols!("", $tail)
    };
}

pub(crate) use message_select_cols;
pub(crate) use message_select_no_preview;

pub(crate) const UPDATE_MESSAGE_REGION_SQL: &str = "UPDATE messages SET region_scope = ?2, region_scope_matches_json = ?3, route_type_raw_value = CASE WHEN direction_raw_value = 0 AND (route_type_raw_value IS NULL OR route_type_raw_value < 0) THEN ?4 ELSE route_type_raw_value END WHERE id = ?1;";

const PENDING_SEND_COLS: &str = "id, radio_id, kind, message_id, reaction_id, room_message_id, contact_id, channel_id, is_resend, is_single_attempt, is_transmitted, message_text, message_timestamp, local_node_name, sequence, enqueued_at_ms, attempt_count, next_wire_attempt, ack_codes, ack_sent_at_ms, ack_deadline_ms";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MessageStatusUpdate {
    pub updated: bool,
    pub reaction: Option<ReactionAdmission>,
}

pub(crate) fn compute_text_searchable_override(text: &str) -> Option<String> {
    if is_mco_image_text(text) {
        return Some(String::new());
    }
    if text.starts_with(mc1_codecs::mecp::MECP_WIRE_PREFIX)
        && let Some(expanded) = mc1_codecs::mecp::searchable_text(text)
        && expanded != text
    {
        return Some(expanded);
    }
    if text.contains(mc1_codecs::meshseq::TEXT_PREFIX) {
        return match prose_excluding_sequences(text) {
            None => Some(String::new()),
            Some(Cow::Owned(prose)) if prose != text => Some(prose),
            _ => None,
        };
    }
    None
}

pub(crate) fn compute_searchable_text_override(
    payload_kind: MessagePayloadKind,
    text: &str,
) -> Option<String> {
    match payload_kind {
        MessagePayloadKind::McoImage | MessagePayloadKind::MeshSeq => Some(String::new()),
        MessagePayloadKind::Text => compute_text_searchable_override(text),
    }
}

pub(crate) fn map_message_row(row: &Row<'_>) -> Result<MessageDto, StorageError> {
    let col_count = row.as_ref().column_count();
    let channel_id = opt_blob_uuid(row, 4)?;
    let direction: i64 = row.get(9)?;
    let status_raw: String = row.get(10)?;
    let status = MessageStatus::from_sql(direction, channel_id.is_some(), &status_raw)?;
    let raw_route: Option<i64> = row.get(34)?;
    let route_type = raw_route
        .and_then(|v| u8::try_from(v).ok())
        .filter(|v| *v <= 3);
    let matches_json: String = row.get(36)?;
    let region_scope_matches: Vec<String> = serde_json::from_str(&matches_json)?;
    let transport_raw_value = Some(MessageTransport::from_i64(row.get(37)?).as_i64() as u8);
    let payload_kind_raw: String = row.get(38)?;
    let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
    let media_sha256 = opt_blob_sha256(row, col_count - 2)?;
    let updated_at_ms: i64 = row.get(col_count - 1)?;
    crate::db::row_dto!(row => MessageDto {
        admitted_seq: g 0, id: u 1, radio_id: u 2, contact_id: ou 3, channel_id = channel_id,
        text: g 5, timestamp: g 6, created_at_ms: g 7, sort_date_ms: g 8, direction = direction,
        status = status, text_type: g 11, ack_code: g 12, path_length: g 13, snr: g 14,
        rssi: g 15, path_nodes: g 16, sender_key_prefix: g 17, sender_node_name: g 18,
        reply_to_id: ou 19, round_trip_time: g 20, heard_repeats: g 21, send_count: g 22,
        retry_attempt: g 23, max_retry_attempts: g 24, deduplication_key: g 25,
        link_preview_url: g 26, link_preview_title: g 27, link_preview_image_data = None,
        link_preview_icon_data = None, link_preview_fetched = false, contains_self_mention: g 28,
        mention_seen: g 29, failure_seen: g 30, timestamp_corrected: g 31, sender_timestamp: g 32,
        reaction_summary: g 33,
        route_type = route_type, region_scope: g 35, region_scope_matches = region_scope_matches,
        transport_raw_value = transport_raw_value, payload_kind = payload_kind,
        media_blob: g 39, media_sha256 = media_sha256, has_wire_send_time: g 40,
        has_inline_media: g 41, updated_at_ms = updated_at_ms,
    })
}

pub(crate) fn map_message_row_with_transport(
    row: &Row<'_>,
) -> Result<(MessageDto, MessageTransport), StorageError> {
    let message = map_message_row(row)?;
    let transport = if message.payload_kind != MessagePayloadKind::Text {
        message.payload_kind.to_transport()
    } else {
        MessageTransport::from_i64(i64::from(message.transport_raw_value.unwrap_or(0)))
    };
    Ok((message, transport))
}

const ACK_CODE_LEN: usize = 4;

pub fn pack_ack_codes(codes: &[Vec<u8>]) -> Result<Vec<u8>, StorageError> {
    let mut out = Vec::with_capacity(codes.len() * ACK_CODE_LEN);
    for code in codes {
        if code.len() != ACK_CODE_LEN {
            return Err(StorageError::Io(io::Error::new(
                ErrorKind::InvalidData,
                "ack_code",
            )));
        }
        out.extend_from_slice(code);
    }
    Ok(out)
}

pub fn unpack_ack_codes(blob: &[u8]) -> Result<Vec<Vec<u8>>, StorageError> {
    if !blob.len().is_multiple_of(ACK_CODE_LEN) {
        return Err(StorageError::Io(io::Error::new(
            ErrorKind::InvalidData,
            "ack_code",
        )));
    }
    Ok(blob
        .as_chunks::<ACK_CODE_LEN>()
        .0
        .iter()
        .map(|chunk| chunk.to_vec())
        .collect())
}

pub fn infer_channel_transport(
    channel_id: Option<UuidBytes>,
    is_outgoing: bool,
    text: &str,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<&str>,
    deduplication_key: Option<&str>,
) -> MessageTransport {
    let Some(ch_id) = channel_id else {
        return MessageTransport::Text;
    };
    if is_mco_image_text(text) {
        let is_datagram = if is_outgoing {
            is_mco_image_channel_data_text(text)
        } else {
            let digest = Sha256::digest(text.as_bytes());
            let hash_prefix = encode_hex_upper(&digest[..4]);
            let plain_suffix = format!("-0-{}-{hash_prefix}", sender_node_name.unwrap_or(""));
            let plain_ch_id_key = format!("ch-{}{plain_suffix}", format_uuid_upper(&ch_id));
            sender_timestamp == Some(0)
                && deduplication_key.is_none_or(|k| {
                    k != plain_ch_id_key
                        && !(k.starts_with("ch-")
                            && k.ends_with(&plain_suffix)
                            && k.get(3..k.len() - plain_suffix.len()).is_some_and(|s| {
                                !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
                            }))
                })
        };
        return if is_datagram {
            MessageTransport::ChannelDataMcoImage
        } else {
            MessageTransport::Text
        };
    }
    let is_mesh_seq = if is_outgoing {
        sender_node_name.is_some() && parse_channel_mesh_seq(text).is_some()
    } else {
        let ch_uuid = format_uuid_upper(&ch_id);
        let has_sq1_prefix = deduplication_key.is_some_and(|k| {
            k.starts_with(&format!("ch-{ch_uuid}-sq1-"))
                || (k.starts_with("ch-")
                    && k.get(3..)
                        .and_then(|rest| rest.split_once("-sq1-"))
                        .is_some_and(|(slot, _)| {
                            !slot.is_empty() && slot.bytes().all(|b| b.is_ascii_digit())
                        }))
        });
        has_sq1_prefix && parse_channel_mesh_seq(text).is_some()
    };
    if is_mesh_seq {
        MessageTransport::ChannelDataMeshSeq
    } else {
        MessageTransport::Text
    }
}

pub(crate) fn infer_message_dto_transport(dto: &MessageDto) -> MessageTransport {
    infer_channel_transport(
        dto.channel_id,
        dto.direction == MESSAGE_DIRECTION_OUTGOING,
        &dto.text,
        dto.sender_timestamp,
        dto.sender_node_name.as_deref(),
        dto.deduplication_key.as_deref(),
    )
}

macro_rules! message_params {
    (
        $admitted_seq:expr,
        $id:expr,
        $m:expr,
        $ts:expr,
        $sort_ms:expr,
        $dk:expr,
        $route:expr,
        $matches:expr,
        $transport:expr,
        $payload_kind:expr,
        $media_sha256:expr,
        $has_inline_media:expr,
        $searchable_override:expr $(,)?
    ) => {
        params![
            $admitted_seq,
            &$id[..],
            &$m.radio_id[..],
            $m.contact_id.as_ref().map(|b| &b[..]),
            $m.channel_id.as_ref().map(|b| &b[..]),
            &$m.text,
            $ts,
            $m.created_at_ms,
            $sort_ms,
            $m.direction,
            $m.status.as_sql_str(),
            $m.text_type,
            $m.ack_code,
            $m.path_length,
            $m.snr,
            $m.rssi,
            $m.path_nodes.as_deref(),
            $m.sender_key_prefix.as_deref(),
            $m.sender_node_name.as_deref(),
            $m.reply_to_id.as_ref().map(|b| &b[..]),
            $m.round_trip_time,
            $m.heard_repeats,
            $m.send_count,
            $m.retry_attempt,
            $m.max_retry_attempts,
            $dk,
            $m.link_preview_url.as_deref(),
            $m.link_preview_title.as_deref(),
            $m.contains_self_mention,
            $m.mention_seen,
            $m.failure_seen,
            $m.timestamp_corrected,
            $m.sender_timestamp,
            $m.reaction_summary.as_deref(),
            $route,
            $m.region_scope.as_deref(),
            $matches,
            $transport,
            $payload_kind,
            $media_sha256,
            $m.has_wire_send_time,
            $has_inline_media,
            $searchable_override,
            $m.updated_at_ms,
        ]
    };
}

pub(crate) fn resolve_message_dto_transport(dto: &MessageDto) -> MessageTransport {
    if dto.payload_kind != MessagePayloadKind::Text {
        return dto.payload_kind.to_transport();
    }
    match dto.transport_raw_value {
        Some(raw) => MessageTransport::from_i64(i64::from(raw)),
        None => infer_message_dto_transport(dto),
    }
}

fn fetch_channel_canonical_secret_conn(
    conn: &Connection,
    channel_id: UuidBytes,
) -> Result<Option<[u8; 16]>, StorageError> {
    let raw: Option<Vec<u8>> = conn
        .query_row(
            "SELECT canonical_secret FROM channels WHERE id = ?1 LIMIT 1;",
            [&channel_id[..]],
            |r| r.get(0),
        )
        .optional()?;
    Ok(raw.and_then(|bytes| bytes.try_into().ok()))
}

fn dedup_key_taken_by_other_conn(
    conn: &Connection,
    radio_id: UuidBytes,
    dedup_key: &str,
    self_id: UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM messages WHERE radio_id = ?1 AND deduplication_key = ?2 AND id != ?3);",
        params![&radio_id[..], dedup_key, &self_id[..]],
    )
}

fn compute_channel_datagram_dedup_key(
    secret: &[u8; 16],
    dto: &MessageDto,
    payload_kind: MessagePayloadKind,
    effective_ts: u32,
) -> Option<String> {
    match payload_kind {
        MessagePayloadKind::McoImage => {
            if let Some(raw) = dto.media_blob.as_deref() {
                Some(channel_datagram_dedup_key(
                    secret,
                    MCO_IMAGE_APP_DATA_TYPE,
                    raw,
                ))
            } else {
                classify_channel_datagram_for_transport(
                    MessageTransport::ChannelDataMcoImage,
                    &dto.text,
                    effective_ts,
                    dto.sender_timestamp,
                    dto.sender_node_name.as_deref(),
                )
                .map(|(data_type, raw)| channel_datagram_dedup_key(secret, data_type, &raw))
            }
        }
        MessagePayloadKind::MeshSeq => {
            if let Some(raw) = dto.media_blob.as_deref() {
                Some(channel_datagram_dedup_key(
                    secret,
                    MESH_SEQ_APP_DATA_TYPE,
                    raw,
                ))
            } else {
                classify_channel_datagram_for_transport(
                    MessageTransport::ChannelDataMeshSeq,
                    &dto.text,
                    effective_ts,
                    dto.sender_timestamp,
                    dto.sender_node_name.as_deref(),
                )
                .map(|(data_type, raw)| channel_datagram_dedup_key(secret, data_type, &raw))
            }
        }
        MessagePayloadKind::Text => None,
    }
}

fn fallback_incoming_dedup_key(dto: &MessageDto, wire_sender_ts: u32) -> String {
    let conv_id = dto.contact_id.or(dto.channel_id).unwrap_or([0u8; 16]);
    let mut hasher = Sha256::new();
    hasher.update(dto.radio_id);
    hasher.update(conv_id);
    hasher.update(wire_sender_ts.to_be_bytes());
    hasher.update([dto.text_type]);
    if let Some(prefix) = dto.sender_key_prefix.as_deref() {
        hasher.update((prefix.len() as u32).to_be_bytes());
        hasher.update(prefix);
    }
    if let Some(sender) = dto.sender_node_name.as_deref() {
        hasher.update((sender.len() as u32).to_be_bytes());
        hasher.update(sender.as_bytes());
    }
    hasher.update((dto.text.len() as u32).to_be_bytes());
    hasher.update(dto.text.as_bytes());
    if let Some(blob) = dto.media_blob.as_deref() {
        hasher.update(blob);
    }
    let digest = hasher.finalize();
    format!("in:v1:{}", encode_hex_lower(&digest[..16]))
}

fn resolve_message_dedup_key_conn(
    conn: &Connection,
    dto: &MessageDto,
    payload_kind: MessagePayloadKind,
    effective_ts: u32,
) -> Result<String, StorageError> {
    if dto.direction == MESSAGE_DIRECTION_OUTGOING {
        if let Some(existing) = dto.deduplication_key.as_deref().filter(|k| !k.is_empty()) {
            return Ok(existing.to_owned());
        }
        if payload_kind != MessagePayloadKind::Text
            && let Some(channel_id) = dto.channel_id
            && let Some(secret) = fetch_channel_canonical_secret_conn(conn, channel_id)?
            && let Some(dk) =
                compute_channel_datagram_dedup_key(&secret, dto, payload_kind, effective_ts)
            && !dedup_key_taken_by_other_conn(conn, dto.radio_id, &dk, dto.id)?
        {
            return Ok(dk);
        }
        let conv_id = dto.contact_id.or(dto.channel_id).unwrap_or(dto.radio_id);
        let nonce = if dto.id != [0u8; 16] {
            dto.id
        } else {
            new_uuid_v4()?
        };
        let candidate = outgoing_message_dedup_key(&conv_id, dto.created_at_ms, &nonce);
        if !dedup_key_taken_by_other_conn(conn, dto.radio_id, &candidate, dto.id)? {
            return Ok(candidate);
        }
        let fresh_nonce = new_uuid_v4()?;
        return Ok(outgoing_message_dedup_key(
            &conv_id,
            dto.created_at_ms,
            &fresh_nonce,
        ));
    }

    if let Some(existing) = dto.deduplication_key.as_deref().filter(|k| !k.is_empty()) {
        return Ok(existing.to_owned());
    }
    let wire_sender_ts = dto.sender_timestamp.unwrap_or(effective_ts);
    if let Some(channel_id) = dto.channel_id {
        if let Some(secret) = fetch_channel_canonical_secret_conn(conn, channel_id)? {
            match payload_kind {
                MessagePayloadKind::Text => {
                    return Ok(channel_text_dedup_key(
                        &secret,
                        wire_sender_ts,
                        dto.sender_node_name.as_deref(),
                        &dto.text,
                    ));
                }
                MessagePayloadKind::McoImage | MessagePayloadKind::MeshSeq => {
                    if let Some(dk) =
                        compute_channel_datagram_dedup_key(&secret, dto, payload_kind, effective_ts)
                    {
                        return Ok(dk);
                    }
                }
            }
        }
        return Ok(fallback_incoming_dedup_key(dto, wire_sender_ts));
    }
    if let Some(prefix) = dto
        .sender_key_prefix
        .as_deref()
        .and_then(|p| <[u8; DM_SENDER_PREFIX_LEN]>::try_from(p).ok())
    {
        return Ok(direct_message_dedup_key(
            &prefix,
            wire_sender_ts,
            dto.text_type,
            &dto.text,
        ));
    }
    Ok(fallback_incoming_dedup_key(dto, wire_sender_ts))
}

pub(crate) fn insert_message_tx(
    tx: &Transaction<'_>,
    dto: &MessageDto,
) -> Result<i64, StorageError> {
    insert_message_with_transport_tx(tx, dto, resolve_message_dto_transport(dto))
}

pub(crate) fn insert_message_with_transport_tx(
    tx: &Transaction<'_>,
    dto: &MessageDto,
    transport: MessageTransport,
) -> Result<i64, StorageError> {
    check_opt_finite(dto.snr, "snr")?;
    if !dto
        .status
        .matches_context(dto.direction, dto.channel_id.is_some())
    {
        return Err(StorageError::InvalidData(
            "message status does not match direction or scope",
        ));
    }
    let admitted_seq = next_admitted_seq_tx(tx)?;
    let effective_ts = if dto.timestamp == 0 {
        ms_to_unix_secs_floor(dto.created_at_ms)
    } else {
        dto.timestamp
    };
    let effective_payload_kind = if dto.payload_kind != MessagePayloadKind::Text {
        dto.payload_kind
    } else {
        MessagePayloadKind::from_transport(transport)
    };
    let effective_transport = effective_payload_kind.to_transport();
    let has_inline_media =
        effective_payload_kind == MessagePayloadKind::Text && has_inline_media_text(&dto.text);
    let searchable_override = compute_searchable_text_override(effective_payload_kind, &dto.text);
    let effective_dedup =
        resolve_message_dedup_key_conn(tx, dto, effective_payload_kind, effective_ts)?;
    let effective_id = if dto.id == [0u8; 16] {
        derive_message_id(&dto.radio_id, &effective_dedup)
    } else {
        dto.id
    };
    let media_kind_str = match effective_payload_kind {
        MessagePayloadKind::MeshSeq => "mesh_seq",
        MessagePayloadKind::McoImage | MessagePayloadKind::Text => "mco_image",
    };
    let effective_media_sha256: Option<[u8; 32]> = if let Some(bytes) = dto.media_blob.as_deref() {
        Some(upsert_media_blob_tx(
            tx,
            media_kind_str,
            dto.created_at_ms,
            bytes,
        )?)
    } else {
        dto.media_sha256
    };
    let matches_json = serde_json::to_string(&dto.region_scope_matches)?;
    tx.execute(
        "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key, link_preview_url, link_preview_title, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary, route_type_raw_value, region_scope, region_scope_matches_json, transport_raw_value, payload_kind, media_sha256, has_wire_send_time, has_inline_media, searchable_text_override, updated_at_ms) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40,?41,?42,?43,?44);",
        message_params!(
            admitted_seq,
            effective_id,
            dto,
            effective_ts,
            dto.sort_date_ms,
            &effective_dedup,
            dto.route_type.map(i64::from),
            &matches_json,
            effective_transport.as_i64(),
            effective_payload_kind.as_sql_str(),
            effective_media_sha256.as_ref().map(|h| &h[..]),
            has_inline_media,
            searchable_override.as_deref(),
        ),
    )?;
    let mut inserted_dto = dto.clone();
    inserted_dto.admitted_seq = admitted_seq;
    inserted_dto.id = effective_id;
    inserted_dto.timestamp = effective_ts;
    inserted_dto.deduplication_key = Some(effective_dedup);
    inserted_dto.payload_kind = effective_payload_kind;
    inserted_dto.transport_raw_value = Some(effective_transport.as_i64() as u8);
    inserted_dto.media_sha256 = effective_media_sha256;
    inserted_dto.has_inline_media = has_inline_media;
    reconcile_pending_reactions_for_message_tx(tx, &inserted_dto)?;
    Ok(admitted_seq)
}

impl SqliteStore {
    pub fn derive_incoming_message_id(
        &self,
        dto: &MessageDto,
    ) -> Result<(UuidBytes, String), StorageError> {
        let transport = resolve_message_dto_transport(dto);
        let payload_kind = if dto.payload_kind != MessagePayloadKind::Text {
            dto.payload_kind
        } else {
            MessagePayloadKind::from_transport(transport)
        };
        let effective_ts = if dto.timestamp == 0 {
            ms_to_unix_secs_floor(dto.created_at_ms)
        } else {
            dto.timestamp
        };
        let dedup_key = self.with_read(|conn| {
            resolve_message_dedup_key_conn(conn, dto, payload_kind, effective_ts)
        })?;
        let id = derive_message_id(&dto.radio_id, &dedup_key);
        Ok((id, dedup_key))
    }

    pub fn save_message(&self, dto: &MessageDto) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            if dto.direction == MESSAGE_DIRECTION_INCOMING && dto.deduplication_key.is_none() {
                let transport = resolve_message_dto_transport(dto);
                let payload_kind = if dto.payload_kind != MessagePayloadKind::Text {
                    dto.payload_kind
                } else {
                    MessagePayloadKind::from_transport(transport)
                };
                let effective_ts = if dto.timestamp == 0 {
                    ms_to_unix_secs_floor(dto.created_at_ms)
                } else {
                    dto.timestamp
                };
                let base_dk = resolve_message_dedup_key_conn(tx, dto, payload_kind, effective_ts)?;
                if dedup_key_taken_by_other_conn(tx, dto.radio_id, &base_dk, dto.id)? {
                    let mut adjusted = dto.clone();
                    let disambig_id = if dto.id != [0u8; 16] {
                        dto.id
                    } else {
                        new_uuid_v4()?
                    };
                    let mut cand =
                        format!("{base_dk}#{}", mc1_codecs::format_uuid_upper(&disambig_id));
                    while dedup_key_taken_by_other_conn(tx, dto.radio_id, &cand, dto.id)? {
                        let fresh = new_uuid_v4()?;
                        cand = format!("{base_dk}#{}", mc1_codecs::format_uuid_upper(&fresh));
                    }
                    adjusted.deduplication_key = Some(cand);
                    insert_message_with_transport_tx(tx, &adjusted, transport)?;
                    return Ok(());
                }
            }
            insert_message_tx(tx, dto)?;
            Ok(())
        })
    }

    pub fn fetch_message(&self, id: UuidBytes) -> Result<Option<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                message_select_no_preview!("WHERE id = ?1 LIMIT 1;"),
                [&id[..]],
                map_message_row,
            )
        })
    }

    pub fn fetch_message_by_dedup_key(
        &self,
        deduplication_key: &str,
        radio_id: UuidBytes,
    ) -> Result<Option<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                message_select_no_preview!(
                    "WHERE deduplication_key = ?1 AND radio_id = ?2 LIMIT 1;"
                ),
                params![deduplication_key, &radio_id[..]],
                map_message_row,
            )
        })
    }

    pub fn fetch_last_messages(
        &self,
        radio_id: UuidBytes,
        contact_ids: &[UuidBytes],
        limit: usize,
    ) -> Result<BTreeMap<UuidBytes, Vec<MessageDto>>, StorageError> {
        let lim = clamp_sql_limit(limit);
        let sql = message_select_no_preview!(
            "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"
        );
        self.with_read_tx(|tx| {
            query_last_messages(
                tx,
                sql,
                contact_ids.iter().map(|&cid| {
                    (
                        cid,
                        [
                            Value::Blob(cid.to_vec()),
                            Value::Blob(radio_id.to_vec()),
                            Value::Integer(lim),
                        ],
                    )
                }),
            )
        })
    }

    pub fn fetch_last_channel_messages(
        &self,
        radio_id: UuidBytes,
        channel_ids: &[UuidBytes],
        limit: usize,
    ) -> Result<BTreeMap<UuidBytes, Vec<MessageDto>>, StorageError> {
        let lim = clamp_sql_limit(limit);
        let sql = message_select_no_preview!(
            "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"
        );
        self.with_read_tx(|tx| {
            query_last_messages(
                tx,
                sql,
                channel_ids.iter().map(|&cid| {
                    (
                        cid,
                        [
                            Value::Blob(cid.to_vec()),
                            Value::Blob(radio_id.to_vec()),
                            Value::Integer(lim),
                        ],
                    )
                }),
            )
        })
    }

    pub fn fetch_channel_message_candidates(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                message_select_no_preview!(
                    "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"
                ),
                params![&channel_id[..], &radio_id[..], clamp_sql_limit(limit)],
                map_message_row,
            )
        })
    }

    pub fn find_channel_message_for_reaction(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        parsed: &ParsedReaction,
        local_node_name: Option<&str>,
        limit: usize,
    ) -> Result<Option<MessageDto>, StorageError> {
        let wanted = ChannelReactionTarget {
            sender_name: parsed.target_sender.clone(),
            message_hash: parsed.message_hash.clone(),
        };
        let candidates = self.with_read(|conn| {
            query_all(
                conn,
                message_select_no_preview!(
                    "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"
                ),
                params![&channel_id[..], &radio_id[..], clamp_sql_limit(limit)],
                map_message_row_with_transport,
            )
        })?;
        Ok(candidates.into_iter().find_map(|(c, _)| {
            let target = crate::store::reactions::channel_reaction_target(&c, local_node_name);
            (target.as_ref() == Some(&wanted)).then_some(c)
        }))
    }

    pub fn fetch_dm_message_candidates(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                message_select_no_preview!("WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"),
                params![&contact_id[..], &radio_id[..], clamp_sql_limit(limit)],
                map_message_row,
            )
        })
    }

    pub fn find_dm_message_for_reaction(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        message_hash: &str,
        limit: usize,
    ) -> Result<Option<MessageDto>, StorageError> {
        let candidates = self.fetch_dm_message_candidates(radio_id, contact_id, limit)?;
        for candidate in candidates {
            if is_reaction_text(&candidate.text, true) {
                continue;
            }
            let ts = candidate.sender_timestamp.unwrap_or(candidate.timestamp);
            if generate_message_hash(&candidate.text, ts) == message_hash {
                return Ok(Some(candidate));
            }
        }
        Ok(None)
    }
}

fn query_last_messages<K: Ord>(
    tx: &rusqlite::Connection,
    sql: &str,
    items: impl IntoIterator<Item = (K, [Value; 3])>,
) -> Result<BTreeMap<K, Vec<MessageDto>>, StorageError> {
    let mut stmt = tx.prepare(sql)?;
    let mut out = BTreeMap::new();
    for (key, vals) in items {
        let mut rows = stmt.query(rusqlite::params_from_iter(vals))?;
        let mut msgs = Vec::new();
        while let Some(r) = rows.next()? {
            msgs.push(map_message_row(r)?);
        }
        msgs.reverse();
        out.insert(key, msgs);
    }
    Ok(out)
}

fn mark_mentions_seen_tx(
    tx: &Transaction<'_>,
    where_sql: &str,
    p: impl rusqlite::Params + Copy,
) -> Result<Vec<UuidBytes>, StorageError> {
    let ids = query_all(
        tx,
        &format!("SELECT id FROM messages WHERE {where_sql} ORDER BY timestamp ASC;"),
        p,
        |r| Ok(blob_uuid(r, 0)?),
    )?;
    if !ids.is_empty() {
        let mut stmt = tx.prepare("UPDATE messages SET mention_seen = 1 WHERE id = ?1;")?;
        for id in &ids {
            stmt.execute([&id[..]])?;
        }
    }
    Ok(ids)
}

pub const DIRECT_UNSEEN_MENTIONS_WHERE: &str =
    "contact_id = ?1 AND channel_id IS NULL AND contains_self_mention = 1 AND mention_seen = 0";
pub const CHANNEL_UNSEEN_MENTIONS_WHERE: &str =
    "channel_id = ?1 AND +radio_id = ?2 AND contains_self_mention = 1 AND mention_seen = 0";

impl SqliteStore {
    pub fn mark_mention_seen(&self, message_id: UuidBytes) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let parent = query_opt(
                tx,
                "SELECT radio_id, contact_id, channel_id FROM messages WHERE id = ?1 LIMIT 1;",
                [&message_id[..]],
                |r| Ok((blob_uuid(r, 0)?, opt_blob_uuid(r, 1)?, opt_blob_uuid(r, 2)?)),
            )?;
            if let Some((radio_id, contact_id, channel_id)) = parent {
                tx.execute(
                    "UPDATE messages SET mention_seen = 1, updated_at_ms = ?2 WHERE id = ?1;",
                    params![&message_id[..], wall_clock_now_ms()],
                )?;
                if let Some(cid) = contact_id {
                    recompute_contact_conversation_stats_tx(tx, &cid)?;
                }
                if let Some(ch_id) = channel_id {
                    recompute_channel_conversation_stats_tx(tx, &radio_id, &ch_id)?;
                }
            }
            Ok(())
        })
    }

    pub fn mark_direct_mentions_seen_returning_ids(
        &self,
        contact_id: UuidBytes,
    ) -> Result<Vec<UuidBytes>, StorageError> {
        self.with_write_tx(|tx| {
            let ids = mark_mentions_seen_tx(tx, DIRECT_UNSEEN_MENTIONS_WHERE, [&contact_id[..]])?;
            recompute_contact_conversation_stats_tx(tx, &contact_id)?;
            Ok(ids)
        })
    }

    pub fn mark_channel_mentions_seen_returning_ids(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
    ) -> Result<Vec<UuidBytes>, StorageError> {
        self.with_write_tx(|tx| {
            let ids = mark_mentions_seen_tx(
                tx,
                CHANNEL_UNSEEN_MENTIONS_WHERE,
                params![&channel_id[..], &radio_id[..]],
            )?;
            recompute_channel_conversation_stats_tx(tx, &radio_id, &channel_id)?;
            Ok(ids)
        })
    }

    pub fn update_message_status_unless_delivered_with_reaction(
        &self,
        id: UuidBytes,
        status: MessageStatus,
    ) -> Result<MessageStatusUpdate, StorageError> {
        self.with_write_tx(|tx| {
            let Some((direction, is_channel, prev_status)) = query_msg_status_tx(tx, id)? else {
                return Ok(MessageStatusUpdate {
                    updated: false,
                    reaction: None,
                });
            };
            if !status.matches_context(direction, is_channel) {
                return Err(StorageError::InvalidData(
                    "message status does not match direction or scope",
                ));
            }
            if prev_status.is_delivered() {
                return Ok(MessageStatusUpdate {
                    updated: false,
                    reaction: None,
                });
            }
            let fail_clause = if status.is_failed() && !prev_status.is_failed() {
                ", failure_seen = 0"
            } else {
                ""
            };
            tx.execute(
                &format!("UPDATE messages SET status = ?2{fail_clause} WHERE id = ?1;"),
                params![&id[..], status.as_sql_str()],
            )?;
            Ok(MessageStatusUpdate {
                updated: true,
                reaction: None,
            })
        })
    }

    pub fn update_message_retry_status(
        &self,
        id: UuidBytes,
        status: MessageStatus,
        retry_attempt: i64,
        max_retry_attempts: i64,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let Some((direction, is_channel, prev_status)) = query_msg_status_tx(tx, id)? else {
                return Ok(());
            };
            if !status.matches_context(direction, is_channel) {
                return Err(StorageError::InvalidData(
                    "message status does not match direction or scope",
                ));
            }
            if prev_status.is_delivered() || prev_status.is_failed() {
                return Ok(());
            }
            tx.execute(
                "UPDATE messages SET status = ?2, retry_attempt = ?3, max_retry_attempts = ?4 WHERE id = ?1;",
                params![&id[..], status.as_sql_str(), retry_attempt, max_retry_attempts],
            )?;
            Ok(())
        })
    }

    pub fn update_message_timestamp(
        &self,
        id: UuidBytes,
        timestamp: u32,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE messages SET timestamp = ?2 WHERE id = ?1;",
            params![&id[..], timestamp],
        )?;
        Ok(())
    }

    pub fn update_message_deduplication_key(
        &self,
        id: UuidBytes,
        deduplication_key: &str,
    ) -> Result<(), StorageError> {
        if deduplication_key.is_empty() {
            return Ok(());
        }
        self.with_write_tx(|tx| {
            let Some(radio_id) = query_opt(
                tx,
                "SELECT radio_id FROM messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| Ok(blob_uuid(r, 0)?),
            )?
            else {
                return Ok(());
            };
            if !dedup_key_taken_by_other_conn(tx, radio_id, deduplication_key, id)? {
                tx.execute(
                    "UPDATE messages SET deduplication_key = ?2 WHERE id = ?1;",
                    params![&id[..], deduplication_key],
                )?;
            }
            Ok(())
        })
    }

    pub fn update_message_media_blob_and_dedup_key(
        &self,
        id: UuidBytes,
        media_blob: &[u8],
        deduplication_key: &str,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let Some((radio_id, payload_kind_raw, created_at_ms)) = query_opt(
                tx,
                "SELECT radio_id, payload_kind, created_at_ms FROM messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| {
                    Ok((
                        blob_uuid(r, 0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, i64>(2)?,
                    ))
                },
            )?
            else {
                return Ok(());
            };
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
            let media_kind_str = match payload_kind {
                MessagePayloadKind::MeshSeq => "mesh_seq",
                MessagePayloadKind::McoImage | MessagePayloadKind::Text => "mco_image",
            };
            let sha = upsert_media_blob_tx(tx, media_kind_str, created_at_ms, media_blob)?;
            if !deduplication_key.is_empty()
                && !dedup_key_taken_by_other_conn(tx, radio_id, deduplication_key, id)?
            {
                tx.execute(
                    "UPDATE messages SET media_sha256 = ?2, deduplication_key = ?3 WHERE id = ?1;",
                    params![&id[..], &sha[..], deduplication_key],
                )?;
            } else {
                tx.execute(
                    "UPDATE messages SET media_sha256 = ?2 WHERE id = ?1;",
                    params![&id[..], &sha[..]],
                )?;
            }
            Ok(())
        })
    }

    pub fn commit_outgoing_direct_message_timestamp(
        &self,
        id: UuidBytes,
        timestamp: u32,
    ) -> Result<bool, StorageError> {
        self.with_write_tx(|tx| {
            let Some((_, _, status)) = query_msg_status_tx(tx, id)? else {
                return Ok(false);
            };
            if status.is_delivered() {
                return Ok(false);
            }
            tx.execute(
                "UPDATE messages SET timestamp = ?2 WHERE id = ?1;",
                params![&id[..], timestamp],
            )?;
            Ok(true)
        })
    }

    pub fn update_message_ack(
        &self,
        id: UuidBytes,
        ack_code: u32,
        status: DmDeliveryStatus,
        round_trip_time: Option<u32>,
    ) -> Result<Option<ReactionAdmission>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((direction, is_channel, prev_status)) = query_msg_status_tx(tx, id)? else {
                return Ok(None);
            };
            if direction != MESSAGE_DIRECTION_OUTGOING || is_channel {
                return Err(StorageError::InvalidData(
                    "ack status update requires outgoing DM message",
                ));
            }
            let next_status = MessageStatus::DmOutgoing(status);
            if prev_status.is_delivered() && next_status != prev_status {
                return Ok(None);
            }
            if prev_status.is_failed()
                && status != DmDeliveryStatus::Delivered
                && next_status != prev_status
            {
                return Ok(None);
            }
            tx.execute(
                "UPDATE messages SET ack_code = ?2, status = ?3, round_trip_time = ?4 WHERE id = ?1;",
                params![&id[..], ack_code, status.as_sql_str(), round_trip_time],
            )?;
            Ok(None)
        })
    }

    pub fn batch_update_message_regions(
        &self,
        updates: &[(UuidBytes, Option<String>, Vec<String>)],
    ) -> Result<(), StorageError> {
        if updates.is_empty() {
            return Ok(());
        }
        let tc_flood = i64::from(meshcore::RouteType::TcFlood.as_byte());
        self.with_write_tx(|tx| {
            let mut stmt = tx.prepare(UPDATE_MESSAGE_REGION_SQL)?;
            for (id, scope, matches) in updates {
                let matches_json = serde_json::to_string(matches)?;
                stmt.execute(params![&id[..], scope.as_deref(), &matches_json, tc_flood])?;
            }
            Ok(())
        })
    }

    pub fn increment_message_send_count(&self, id: UuidBytes) -> Result<i64, StorageError> {
        self.with_write_tx(|tx| {
            let changed = tx.execute(
                "UPDATE messages SET send_count = send_count + 1 WHERE id = ?1;",
                [&id[..]],
            )?;
            if changed == 0 {
                return Ok(0);
            }
            let count: i64 = tx.query_row(
                "SELECT send_count FROM messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| r.get(0),
            )?;
            Ok(count)
        })
    }
}

impl SqliteStore {
    pub fn delete_message_with_parent_recompute(
        &self,
        id: UuidBytes,
    ) -> Result<(Vec<UuidBytes>, bool, bool), StorageError> {
        self.with_write_tx(|tx| {
            let parent = query_opt(
                tx,
                "SELECT radio_id, contact_id, channel_id FROM messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| Ok((blob_uuid(r, 0)?, opt_blob_uuid(r, 1)?, opt_blob_uuid(r, 2)?)),
            )?;
            let mut deleted_ids = Vec::new();
            let (mut touched_contact, mut touched_channel) = (false, false);
            if let Some((radio_id, contact_id, channel_id)) = parent {
                if tx.execute("DELETE FROM messages WHERE id = ?1;", [&id[..]])? > 0 {
                    deleted_ids.push(id);
                    record_tombstone_tx(
                        tx,
                        SyncEntityKind::Messages,
                        &id,
                        Some(&radio_id),
                        wall_clock_now_ms(),
                    )?;
                }
                if let Some(cid) = contact_id {
                    recompute_contact_conversation_stats_tx(tx, &cid)?;
                    touched_contact = true;
                }
                if let Some(ch_id) = channel_id {
                    recompute_channel_conversation_stats_tx(tx, &radio_id, &ch_id)?;
                    touched_channel = true;
                }
            }
            Ok((deleted_ids, touched_contact, touched_channel))
        })
    }
}

impl SqliteStore {
    pub fn newest_unread_incoming_message(
        &self,
        contact_id: UuidBytes,
    ) -> Result<Option<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                message_select_no_preview!("WHERE contact_id = ?1 AND +channel_id IS NULL AND direction_raw_value = ?2 AND EXISTS (SELECT 1 FROM contacts c WHERE c.id = ?1 AND c.radio_id = messages.radio_id AND (c.last_read_sort_date_ms IS NULL OR messages.sort_date_ms > c.last_read_sort_date_ms OR (messages.sort_date_ms = c.last_read_sort_date_ms AND c.last_read_message_id IS NOT NULL AND messages.id > c.last_read_message_id))) ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT 1;"),
                params![&contact_id[..], MESSAGE_DIRECTION_INCOMING],
                map_message_row,
            )
        })
    }

    pub fn find_sent_channel_message(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        timestamp: u32,
        text: &str,
    ) -> Result<Option<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                message_select_no_preview!("WHERE channel_id = ?1 AND radio_id = ?2 AND timestamp = ?3 AND direction_raw_value = ?4 AND text = ?5 ORDER BY created_at_ms DESC LIMIT 1;"),
                params![&channel_id[..], &radio_id[..], timestamp, MESSAGE_DIRECTION_OUTGOING, text],
                map_message_row,
            )
        })
    }

    pub fn find_active_outgoing_dm(
        &self,
        radio_id: UuidBytes,
        recipient_hash: u8,
    ) -> Result<Option<(UuidBytes, u32)>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                "SELECT m.id, m.timestamp FROM messages m \
                 JOIN contacts c ON c.id = m.contact_id AND c.radio_id = m.radio_id \
                 WHERE m.radio_id = ?1 \
                   AND m.contact_id IS NOT NULL \
                   AND m.channel_id IS NULL \
                   AND m.direction_raw_value = ?2 \
                   AND m.status IN ('pending', 'sent') \
                   AND substr(c.public_key, 1, 1) = ?3 \
                 ORDER BY m.created_at_ms DESC LIMIT 1;",
                params![
                    &radio_id[..],
                    MESSAGE_DIRECTION_OUTGOING,
                    &[recipient_hash][..]
                ],
                |r| Ok((blob_uuid(r, 0)?, r.get::<_, u32>(1)?)),
            )
        })
    }
}

const DM_SENDER_PREFIX_LEN: usize = 6;

#[derive(Debug, Clone, PartialEq)]
pub enum DirectMessageAdmission {
    Discarded,
    Replay(Box<MessageDto>),
    Reaction(Box<ContactDto>),
    Saved(Option<Box<ContactDto>>),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChannelMessageSaveOutcome {
    Saved,
    Duplicate(UuidBytes),
}

fn fetch_current_dm_contact_tx(
    tx: &Transaction<'_>,
    captured_contact: &ContactDto,
    radio_id: UuidBytes,
) -> Result<Option<ContactDto>, StorageError> {
    if captured_contact.radio_id != radio_id {
        return Ok(None);
    }
    let Some(dto) = query_contact_without_avatar_by_id_conn(tx, &captured_contact.id)? else {
        return Ok(None);
    };
    if dto.radio_id != radio_id {
        return Ok(None);
    }
    Ok(Some(dto))
}

fn sender_prefix_matches_vcontact_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    sender_prefix: Option<&[u8]>,
) -> Result<bool, StorageError> {
    let Some(prefix) = sender_prefix.filter(|p| p.len() == DM_SENDER_PREFIX_LEN) else {
        return Ok(false);
    };
    let radio_pk: Option<Vec<u8>> = tx
        .query_row(
            "SELECT public_key FROM radios WHERE radio_id = ?1;",
            [&radio_id[..]],
            |r| r.get(0),
        )
        .optional()?;
    Ok(radio_pk
        .as_deref()
        .and_then(mc1_codecs::zc_vcontact_public_key)
        .is_some_and(|vpk| vpk.starts_with(prefix)))
}

fn unique_dm_sender_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
    prefix: &[u8],
) -> Result<Option<(UuidBytes, String)>, StorageError> {
    if prefix.len() != DM_SENDER_PREFIX_LEN {
        return Ok(None);
    }
    let rows = if let Some(hi) = blob_prefix_upper_bound(prefix) {
        query_all(
            tx,
            "SELECT id, COALESCE(NULLIF(TRIM(nickname), ''), name) FROM contacts WHERE radio_id = ?1 AND public_key >= ?2 AND public_key < ?3 LIMIT 2;",
            params![&radio_id[..], prefix, hi.as_slice()],
            |r| Ok((blob_uuid(r, 0)?, r.get::<_, String>(1)?)),
        )?
    } else {
        query_all(
            tx,
            "SELECT id, COALESCE(NULLIF(TRIM(nickname), ''), name) FROM contacts WHERE radio_id = ?1 AND public_key >= ?2 LIMIT 2;",
            params![&radio_id[..], prefix],
            |r| Ok((blob_uuid(r, 0)?, r.get::<_, String>(1)?)),
        )?
    };
    Ok((rows.len() == 1).then(|| rows.into_iter().next()).flatten())
}

fn saved_direct_message_tx(
    tx: &Transaction<'_>,
    incoming: &MessageDto,
    wire_timestamp: u32,
    lookup_key: &str,
) -> Result<Option<MessageDto>, StorageError> {
    let body = incoming.text.as_bytes();
    if let Some(saved) = query_opt(
        tx,
        message_select_no_preview!("WHERE deduplication_key = ?1 AND radio_id = ?2 LIMIT 1;"),
        params![lookup_key, &incoming.radio_id[..]],
        map_message_row,
    )? {
        let saved_wire_ts = saved
            .sender_timestamp
            .or_else(|| (!saved.timestamp_corrected).then_some(saved.timestamp));
        let prefix_matches = match (
            incoming.sender_key_prefix.as_deref(),
            saved.sender_key_prefix.as_deref(),
        ) {
            (Some(inc_p), Some(sav_p)) => inc_p == sav_p,
            _ => true,
        };
        if saved.direction == MESSAGE_DIRECTION_INCOMING
            && saved.channel_id.is_none()
            && prefix_matches
            && saved.text_type == incoming.text_type
            && saved_wire_ts == Some(wire_timestamp)
            && saved.text.as_bytes() == body
        {
            return Ok(Some(saved));
        }
    }

    let Some(prefix) = incoming.sender_key_prefix.as_deref() else {
        return Ok(None);
    };
    if prefix.len() != DM_SENDER_PREFIX_LEN {
        return Ok(None);
    }

    for sql in [
        message_select_no_preview!(
            "WHERE radio_id = ?1 AND sender_key_prefix = ?2 AND sender_timestamp = ?3 AND direction_raw_value = ?4 AND channel_id IS NULL AND text_type_raw_value = ?5 AND text = ?6 LIMIT 1;"
        ),
        message_select_no_preview!(
            "WHERE radio_id = ?1 AND sender_key_prefix = ?2 AND timestamp = ?3 AND sender_timestamp IS NULL AND timestamp_corrected = 0 AND direction_raw_value = ?4 AND channel_id IS NULL AND text_type_raw_value = ?5 AND text = ?6 LIMIT 1;"
        ),
    ] {
        if let Some(found) = query_opt(
            tx,
            sql,
            params![
                &incoming.radio_id[..],
                prefix,
                wire_timestamp,
                MESSAGE_DIRECTION_INCOMING,
                incoming.text_type,
                &incoming.text,
            ],
            map_message_row,
        )? {
            return Ok(Some(found));
        }
    }
    Ok(None)
}

fn has_recently_blocked_dm_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
    sender_prefix: Option<&[u8]>,
    wire_timestamp: u32,
    wire_text_type: u8,
    wire_text: &[u8],
) -> Result<bool, StorageError> {
    has_recently_blocked_tx(
        tx,
        radio_id,
        None,
        sender_prefix,
        wire_timestamp,
        Some(wire_text_type),
        wire_text,
    )
}

impl SqliteStore {
    pub fn adopt_orphaned_direct_messages(
        &self,
        radio_id: UuidBytes,
        contacts: &[(UuidBytes, Vec<u8>)],
    ) -> Result<BTreeMap<UuidBytes, usize>, StorageError> {
        if contacts.is_empty() {
            return Ok(BTreeMap::new());
        }
        self.with_write_tx(|tx| {
            let orphans = query_all(
                tx,
                "SELECT id, sender_key_prefix, deduplication_key FROM messages WHERE radio_id = ?1 AND contact_id IS NULL AND channel_id IS NULL AND direction_raw_value = ?2;",
                params![&radio_id[..], MESSAGE_DIRECTION_INCOMING],
                |r| {
                    Ok((
                        blob_uuid(r, 0)?,
                        r.get::<_, Option<Vec<u8>>>(1)?,
                        r.get::<_, String>(2)?,
                    ))
                },
            )?;
            if orphans.is_empty() {
                return Ok(BTreeMap::new());
            }

            let mut existing_contacts: BTreeMap<UuidBytes, bool> = BTreeMap::new();
            for chunk in contacts.chunks(CHUNK_BIND_LIMIT.saturating_sub(1)) {
                let sql = format!(
                    "SELECT id, is_blocked FROM contacts WHERE radio_id = ?1 AND id IN ({});",
                    sql_placeholders(chunk.len(), 2)
                );
                let mut vals = Vec::with_capacity(1 + chunk.len());
                vals.push(Value::Blob(radio_id.to_vec()));
                vals.extend(chunk.iter().map(|(cid, _)| Value::Blob(cid.to_vec())));
                for (cid, is_blocked) in query_all(
                    tx,
                    &sql,
                    rusqlite::params_from_iter(vals),
                    |r| Ok((blob_uuid(r, 0)?, r.get::<_, bool>(1)?)),
                )? {
                    existing_contacts.insert(cid, is_blocked);
                }
            }
            if existing_contacts.is_empty() {
                return Ok(BTreeMap::new());
            }

            let prefix_lens: BTreeSet<usize> = orphans
                .iter()
                .filter_map(|o| o.1.as_deref().filter(|p| !p.is_empty()).map(<[u8]>::len))
                .collect();
            let mut by_prefix: BTreeMap<usize, BTreeMap<&[u8], Option<UuidBytes>>> =
                BTreeMap::new();
            for len in prefix_lens {
                let mut map: BTreeMap<&[u8], Option<UuidBytes>> = BTreeMap::new();
                for (cid, pk) in contacts {
                    if let Some(prefix) = pk.get(..len) {
                        map.entry(prefix)
                            .and_modify(|slot| {
                                if *slot != Some(*cid) {
                                    *slot = None;
                                }
                            })
                            .or_insert(Some(*cid));
                    }
                }
                by_prefix.insert(len, map);
            }

            let mut adopted = BTreeMap::<UuidBytes, usize>::new();
            let mut adopted_msg_ids = Vec::<UuidBytes>::new();
            let mut upd_msg = tx.prepare("UPDATE messages SET contact_id = ?2 WHERE id = ?1;")?;
            let mut del_dup = tx.prepare("DELETE FROM messages WHERE id = ?1;")?;
            let mut has_dup = tx.prepare("SELECT EXISTS(SELECT 1 FROM messages WHERE radio_id = ?1 AND (deduplication_key = ?2 OR deduplication_key = ?3) AND id != ?4);")?;
            let mut seen_dedups = HashSet::new();
            for (msg_id, prefix_opt, dedup) in orphans {
                let Some(prefix) = prefix_opt.as_deref().filter(|p| !p.is_empty()) else { continue };
                let Some(Some(cid)) = by_prefix.get(&prefix.len()).and_then(|m| m.get(prefix)).copied() else { continue };
                if !existing_contacts.contains_key(&cid) {
                    continue;
                }
                let base_dedup = dedup
                    .split_once('#')
                    .map_or(dedup.as_str(), |(base, _)| base);
                let already_present = !seen_dedups.insert(base_dedup.to_owned())
                    || has_dup.query_row(
                        params![&radio_id[..], &dedup, base_dedup, &msg_id[..]],
                        |r| r.get::<_, bool>(0),
                    )?;
                if already_present {
                    del_dup.execute([&msg_id[..]])?;
                    continue;
                }
                upd_msg.execute(params![&msg_id[..], &cid[..]])?;
                *adopted.entry(cid).or_insert(0) += 1;
                adopted_msg_ids.push(msg_id);
            }
            drop(upd_msg);
            drop(del_dup);
            drop(has_dup);

            for msg_id in adopted_msg_ids {
                if let Some(msg) = query_opt(
                    tx,
                    message_select_no_preview!("WHERE id = ?1 LIMIT 1;"),
                    [&msg_id[..]],
                    map_message_row,
                )? {
                    reconcile_pending_reactions_for_message_tx(tx, &msg)?;
                }
            }

            for &cid in adopted.keys() {
                if existing_contacts[&cid] {
                    mark_contact_read_tx(tx, &cid)?;
                }
                recompute_contact_conversation_stats_tx(tx, &cid)?;
            }
            Ok(adopted)
        })
    }

    pub fn admit_direct_message_with_rules(
        &self,
        message: &MessageDto,
        wire_text_type: u8,
        captured_contact: Option<&ContactDto>,
        preference: Option<&TextRulesPreference>,
        is_viewing_contact: bool,
    ) -> Result<(DirectMessageAdmission, bool), StorageError> {
        self.with_write_tx(|tx| {
            let contact = if let Some(captured) = captured_contact {
                let Some(dto) = fetch_current_dm_contact_tx(tx, captured, message.radio_id)? else {
                    return Ok((DirectMessageAdmission::Discarded, false));
                };
                Some(dto)
            } else {
                None
            };

            let effective_ts = if message.timestamp == 0 {
                ms_to_unix_secs_floor(message.created_at_ms)
            } else {
                message.timestamp
            };
            let wire_timestamp = message.sender_timestamp.unwrap_or(effective_ts);
            let dedup_key = resolve_message_dedup_key_conn(
                tx,
                message,
                MessagePayloadKind::Text,
                effective_ts,
            )?;
            let derived_id = derive_message_id(&message.radio_id, &dedup_key);
            if is_tombstoned_conn(tx, SyncEntityKind::Messages, &derived_id)?
                || (message.id != [0u8; 16]
                    && is_tombstoned_conn(tx, SyncEntityKind::Messages, &message.id)?)
            {
                return Ok((DirectMessageAdmission::Discarded, false));
            }
            if let Some(saved) = saved_direct_message_tx(tx, message, wire_timestamp, &dedup_key)? {
                return Ok((DirectMessageAdmission::Replay(Box::new(saved)), false));
            }
            let is_virtual_local_cli = match contact.as_ref() {
                Some(c) => c.is_virtual_local_cli,
                None => sender_prefix_matches_vcontact_tx(
                    tx,
                    &message.radio_id,
                    message.sender_key_prefix.as_deref(),
                )?,
            };
            let is_reaction = contact.is_some() && is_reaction_text(&message.text, true);
            if !is_virtual_local_cli {
                if has_recently_blocked_dm_tx(
                    tx,
                    message.radio_id,
                    message.sender_key_prefix.as_deref(),
                    wire_timestamp,
                    wire_text_type,
                    message.text.as_bytes(),
                )? {
                    return Ok((DirectMessageAdmission::Discarded, false));
                }

                if contact.as_ref().is_none_or(|c| !c.is_blocked) {
                    let conv_name = contact.as_ref().map(|c| {
                        c.nickname
                            .as_deref()
                            .map(str::trim)
                            .filter(|s| !s.is_empty())
                            .unwrap_or(&c.name)
                            .to_owned()
                    });
                    if let Some(recorded) = evaluate_and_record_text_rule_tx(
                        tx,
                        preference,
                        TextRuleEvaluation {
                            radio_id: message.radio_id,
                            kind: TextRulesKind::DirectMessage,
                            conversation_id: contact.as_ref().map(|c| c.id),
                            recorded_conversation_id: None,
                            sender_prefix: message.sender_key_prefix.as_deref(),
                            sender_timestamp: wire_timestamp,
                            wire_text_type,
                            wire_text: message.text.as_bytes(),
                            arrived_at_ms: message.created_at_ms,
                            body: &message.text,
                            conversation_name: conv_name,
                            is_reaction,
                        },
                        |tx| {
                            let unique_sender = match message.sender_key_prefix.as_deref() {
                                Some(prefix) => unique_dm_sender_tx(tx, message.radio_id, prefix)?,
                                None => None,
                            };
                            let (cid, name) = match unique_sender {
                                Some((id, n)) => (Some(id), Some(n)),
                                None => (None, None),
                            };
                            Ok((name.clone(), name, cid))
                        },
                    )? {
                        return Ok((DirectMessageAdmission::Discarded, recorded));
                    }
                }
            }

            if let Some(current) = contact {
                if is_reaction {
                    return Ok((DirectMessageAdmission::Reaction(Box::new(current)), false));
                }
                let mut msg_to_insert = message.clone();
                if !(is_viewing_contact || current.is_blocked)
                    && let Some(wm_ms) = current.last_read_sort_date_ms
                    && msg_to_insert.sort_date_ms.div_euclid(1_000) == wm_ms.div_euclid(1_000)
                    && msg_to_insert.sort_date_ms <= wm_ms
                {
                    let sec_start = wm_ms.div_euclid(1_000) * 1_000;
                    let sec_end = sec_start.saturating_add(1_000);
                    let max_same_sec: Option<i64> = tx.query_row(
                        "SELECT MAX(sort_date_ms) FROM messages WHERE contact_id = ?1 AND channel_id IS NULL AND sort_date_ms >= ?2 AND sort_date_ms < ?3;",
                        params![&current.id[..], sec_start, sec_end],
                        |r| r.get(0),
                    )?;
                    msg_to_insert.sort_date_ms =
                        (wm_ms + 1).max(max_same_sec.unwrap_or(wm_ms) + 1);
                }
                insert_message_tx(tx, &msg_to_insert)?;
                if current.is_blocked {
                    mark_contact_read_tx(tx, &current.id)?;
                    recompute_contact_conversation_stats_tx(tx, &current.id)?;
                } else if is_viewing_contact {
                    let effective_id = if msg_to_insert.id == [0u8; 16] {
                        derived_id
                    } else {
                        msg_to_insert.id
                    };
                    let (next_sort, next_id) = crate::store::channels::advance_read_watermark(
                        current.last_read_sort_date_ms,
                        current.last_read_message_id,
                        Some((msg_to_insert.sort_date_ms, effective_id)),
                    );
                    tx.execute(
                        "UPDATE messages
                         SET mention_seen = 1
                         WHERE id = ?1 AND contains_self_mention = 1 AND mention_seen = 0;",
                        [&effective_id[..]],
                    )?;
                    tx.execute(
                        "UPDATE contacts
                         SET has_unread_reminder = 0,
                             last_read_sort_date_ms = ?2,
                             last_read_message_id = ?3
                         WHERE id = ?1;",
                        params![
                            &current.id[..],
                            next_sort,
                            next_id.as_ref().map(|id| &id[..]),
                        ],
                    )?;
                    recompute_contact_conversation_stats_tx(tx, &current.id)?;
                } else {
                    recompute_contact_conversation_stats_tx(tx, &current.id)?;
                }
                let updated = fetch_current_dm_contact_tx(tx, &current, message.radio_id)?
                    .unwrap_or(current);
                return Ok((
                    DirectMessageAdmission::Saved(Some(Box::new(updated))),
                    false,
                ));
            }
            insert_message_tx(tx, message)?;
            Ok((DirectMessageAdmission::Saved(None), false))
        })
    }

    pub fn save_received_channel_message(
        &self,
        dto: &MessageDto,
        is_viewing_channel: bool,
    ) -> Result<ChannelMessageSaveOutcome, StorageError> {
        self.with_write_tx(|tx| {
            let transport = resolve_message_dto_transport(dto);
            let payload_kind = if dto.payload_kind != MessagePayloadKind::Text {
                dto.payload_kind
            } else {
                MessagePayloadKind::from_transport(transport)
            };
            let effective_ts = if dto.timestamp == 0 {
                ms_to_unix_secs_floor(dto.created_at_ms)
            } else {
                dto.timestamp
            };
            let dk = resolve_message_dedup_key_conn(tx, dto, payload_kind, effective_ts)?;
            if let Some(existing_id) = query_opt(
                tx,
                "SELECT id FROM messages WHERE deduplication_key = ?1 AND radio_id = ?2 LIMIT 1;",
                params![&dk, &dto.radio_id[..]],
                |r| Ok(blob_uuid(r, 0)?),
            )? {
                return Ok(ChannelMessageSaveOutcome::Duplicate(existing_id));
            }
            let derived_id = derive_message_id(&dto.radio_id, &dk);
            let effective_id = if dto.id == [0u8; 16] {
                derived_id
            } else {
                dto.id
            };
            if is_tombstoned_conn(tx, SyncEntityKind::Messages, &derived_id)?
                || (effective_id != derived_id
                    && is_tombstoned_conn(tx, SyncEntityKind::Messages, &effective_id)?)
            {
                return Ok(ChannelMessageSaveOutcome::Duplicate(effective_id));
            }

            let mut msg_to_insert = dto.clone();
            if !is_viewing_channel
                && let Some(channel_id) = dto.channel_id
                && let Some(wm_ms) = tx
                    .query_row(
                        "SELECT last_read_sort_date_ms FROM channels WHERE id = ?1 LIMIT 1;",
                        [&channel_id[..]],
                        |r| r.get::<_, Option<i64>>(0),
                    )
                    .optional()?
                    .flatten()
                && msg_to_insert.sort_date_ms.div_euclid(1_000) == wm_ms.div_euclid(1_000)
                && msg_to_insert.sort_date_ms <= wm_ms
            {
                let sec_start = wm_ms.div_euclid(1_000) * 1_000;
                let sec_end = sec_start.saturating_add(1_000);
                let max_same_sec: Option<i64> = tx.query_row(
                    "SELECT MAX(sort_date_ms) FROM messages WHERE channel_id = ?1 AND +radio_id = ?2 AND sort_date_ms >= ?3 AND sort_date_ms < ?4;",
                    params![&channel_id[..], &dto.radio_id[..], sec_start, sec_end],
                    |r| r.get(0),
                )?;
                msg_to_insert.sort_date_ms = (wm_ms + 1).max(max_same_sec.unwrap_or(wm_ms) + 1);
            }

            insert_message_with_transport_tx(tx, &msg_to_insert, transport)?;
            if let Some(channel_id) = dto.channel_id {
                if is_viewing_channel {
                    mark_channel_read_tx(tx, &channel_id)?;
                    recompute_channel_conversation_stats_tx(tx, &dto.radio_id, &channel_id)?;
                } else {
                    recompute_channel_conversation_stats_tx(tx, &dto.radio_id, &channel_id)?;
                }
            }
            Ok(ChannelMessageSaveOutcome::Saved)
        })
    }

    pub fn admit_direct_message_reaction(
        &self,
        reaction: &ReactionDto,
        contact: &ContactDto,
    ) -> Result<Option<ReactionAdmission>, StorageError> {
        if reaction.contact_id != Some(contact.id) || reaction.radio_id != contact.radio_id {
            return Ok(None);
        }
        self.with_write_tx(|tx| {
            if fetch_current_dm_contact_tx(tx, contact, reaction.radio_id)?.is_none() {
                return Ok(None);
            }
            admit_reaction_tx(tx, reaction)
        })
    }
}

pub const INITIAL_ATTEMPT_COUNT: i64 = 0;

pub(crate) fn map_pending_send_row(row: &Row<'_>) -> Result<PendingSendDto, StorageError> {
    let kind: String = row.get(2)?;
    let target = PendingSendTarget::from_sql(
        &kind,
        opt_blob_uuid(row, 3)?,
        opt_blob_uuid(row, 4)?,
        opt_blob_uuid(row, 5)?,
        opt_blob_uuid(row, 6)?,
        opt_blob_uuid(row, 7)?,
    )?;
    let ack_blob: Option<Vec<u8>> = row.get(18)?;
    let ack_codes = ack_blob.as_deref().map(unpack_ack_codes).transpose()?;
    crate::db::row_dto!(row => PendingSendDto {
        id: u 0, radio_id: u 1, target = target, is_resend: g 8, is_single_attempt: g 9,
        is_transmitted: g 10, message_text: g 11, message_timestamp: g 12,
        local_node_name: g 13, sequence: g 14, enqueued_at_ms: g 15,
        attempt_count: g 16, next_wire_attempt: g 17,
        ack_codes = ack_codes, ack_sent_at_ms: g 19, ack_deadline_ms: g 20,
    })
}

pub(crate) fn next_sequence_for_radio_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
) -> Result<i64, StorageError> {
    let latest: Option<i64> = tx
        .query_row(
            "SELECT sequence FROM local_pending_sends
             WHERE radio_id = ?1
             ORDER BY sequence DESC
             LIMIT 1;",
            [&radio_id[..]],
            |r| r.get(0),
        )
        .optional()?;
    Ok(latest.unwrap_or(0).saturating_add(1))
}

macro_rules! pending_send_params {
    ($d:expr, $seq:expr, $attempt:expr, $ack:expr) => {
        params![
            &$d.id[..],
            &$d.radio_id[..],
            $d.target.kind_sql(),
            $d.target.message_id().as_ref().map(|b| &b[..]),
            $d.target.reaction_id().as_ref().map(|b| &b[..]),
            $d.target.room_message_id().as_ref().map(|b| &b[..]),
            $d.target.contact_id().as_ref().map(|b| &b[..]),
            $d.target.channel_id().as_ref().map(|b| &b[..]),
            $d.is_resend,
            $d.is_single_attempt,
            $d.is_transmitted,
            &$d.message_text,
            $d.message_timestamp,
            $d.local_node_name.as_deref(),
            $seq,
            $d.enqueued_at_ms,
            $attempt,
            $d.next_wire_attempt,
            $ack,
            $d.ack_sent_at_ms,
            $d.ack_deadline_ms,
        ]
    };
}

pub(crate) fn insert_pending_send_row_tx(
    tx: &Transaction<'_>,
    dto: &PendingSendDto,
    sequence: i64,
) -> Result<(), StorageError> {
    let ack_blob = dto.ack_codes.as_deref().map(pack_ack_codes).transpose()?;
    tx.execute(
        "INSERT INTO local_pending_sends (id, radio_id, kind, message_id, reaction_id, room_message_id, contact_id, channel_id, is_resend, is_single_attempt, is_transmitted, message_text, message_timestamp, local_node_name, sequence, enqueued_at_ms, attempt_count, next_wire_attempt, ack_codes, ack_sent_at_ms, ack_deadline_ms) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21);",
        pending_send_params!(dto, sequence, dto.attempt_count, ack_blob.as_deref()),
    )?;
    Ok(())
}

pub(crate) fn insert_pending_send_assigning_sequence_tx(
    tx: &Transaction<'_>,
    dto: &PendingSendDto,
) -> Result<i64, StorageError> {
    let seq = next_sequence_for_radio_tx(tx, &dto.radio_id)?;
    insert_pending_send_row_tx(tx, dto, seq)?;
    Ok(seq)
}

pub(crate) fn has_pending_send_tx(
    conn: &Connection,
    message_id: UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM local_pending_sends WHERE message_id = ?1);",
        [&message_id[..]],
    )
}

impl SqliteStore {
    pub fn insert_pending_send_assigning_sequence(
        &self,
        dto: &PendingSendDto,
    ) -> Result<i64, StorageError> {
        self.with_write_tx(|tx| insert_pending_send_assigning_sequence_tx(tx, dto))
    }

    pub fn mark_pending_send_transmitted(&self, id: UuidBytes) -> Result<bool, StorageError> {
        Ok(self.exec_write(
            "UPDATE local_pending_sends SET is_transmitted = 1 WHERE id = ?1;",
            [&id[..]],
        )? > 0)
    }

    pub fn reset_pending_send_transmitted(&self, id: UuidBytes) -> Result<bool, StorageError> {
        Ok(self.exec_write(
            "UPDATE local_pending_sends
             SET is_transmitted = 0
             WHERE id = ?1 AND ack_deadline_ms IS NULL;",
            [&id[..]],
        )? > 0)
    }

    pub fn reset_untransmitted_pending_send_attempt(
        &self,
        id: UuidBytes,
    ) -> Result<bool, StorageError> {
        Ok(self.exec_write(
            "UPDATE local_pending_sends
             SET attempt_count = ?2, is_transmitted = 0
             WHERE id = ?1 AND is_transmitted = 0 AND ack_deadline_ms IS NULL;",
            params![&id[..], INITIAL_ATTEMPT_COUNT],
        )? > 0)
    }

    pub fn clear_pending_send_ack_deadline_for_retry(
        &self,
        id: UuidBytes,
        next_wire_attempt: u8,
        ack_codes: Option<&[Vec<u8>]>,
    ) -> Result<bool, StorageError> {
        let ack_blob = ack_codes.map(pack_ack_codes).transpose()?;
        Ok(self.exec_write(
            "UPDATE local_pending_sends
             SET is_transmitted = 0,
                 next_wire_attempt = ?2,
                 ack_codes = ?3,
                 ack_sent_at_ms = NULL,
                 ack_deadline_ms = NULL
             WHERE id = ?1;",
            params![&id[..], next_wire_attempt, ack_blob.as_deref()],
        )? > 0)
    }

    pub fn update_pending_send_ack_state(
        &self,
        id: UuidBytes,
        next_wire_attempt: u8,
        ack_codes: Option<&[Vec<u8>]>,
        ack_sent_at_ms: Option<i64>,
        ack_deadline_ms: Option<i64>,
    ) -> Result<bool, StorageError> {
        let ack_blob = ack_codes.map(pack_ack_codes).transpose()?;
        Ok(self.exec_write(
            "UPDATE local_pending_sends
             SET is_transmitted = CASE WHEN ?5 IS NOT NULL THEN 1 ELSE is_transmitted END,
                 next_wire_attempt = ?2,
                 ack_codes = ?3,
                 ack_sent_at_ms = ?4,
                 ack_deadline_ms = ?5
             WHERE id = ?1;",
            params![
                &id[..],
                next_wire_attempt,
                ack_blob.as_deref(),
                ack_sent_at_ms,
                ack_deadline_ms,
            ],
        )? > 0)
    }

    pub fn stage_pending_send_for_retry(
        &self,
        message_id: UuidBytes,
        refreshed_text: Option<&str>,
        dto: &PendingSendDto,
    ) -> Result<Option<(i64, bool)>, StorageError> {
        self.stage_pending_send_replacement(message_id, refreshed_text, dto, false)
    }

    pub fn stage_pending_send_for_resend(
        &self,
        message_id: UuidBytes,
        refreshed_text: Option<&str>,
        dto: &PendingSendDto,
    ) -> Result<Option<(i64, bool)>, StorageError> {
        self.stage_pending_send_replacement(message_id, refreshed_text, dto, true)
    }

    fn stage_pending_send_replacement(
        &self,
        message_id: UuidBytes,
        refreshed_text: Option<&str>,
        dto: &PendingSendDto,
        allow_terminal_resend: bool,
    ) -> Result<Option<(i64, bool)>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((direction, is_channel, status, heard_repeats, payload_kind_raw, existing_text)) =
                query_opt(
                    tx,
                    "SELECT direction_raw_value, channel_id IS NOT NULL, status, heard_repeats, payload_kind, text
                     FROM messages WHERE id = ?1 LIMIT 1;",
                    [&message_id[..]],
                    |r| {
                        Ok((
                            r.get::<_, i64>(0)?,
                            r.get::<_, bool>(1)?,
                            r.get::<_, String>(2)?,
                            r.get::<_, i64>(3)?,
                            r.get::<_, String>(4)?,
                            r.get::<_, String>(5)?,
                        ))
                    },
                )?
            else {
                return Ok(None);
            };
            if direction == MESSAGE_DIRECTION_INCOMING
                || status == "received"
                || (!allow_terminal_resend
                    && (status == "delivered" || (is_channel && status == "sent")))
            {
                return Ok(None);
            }

            let seq = next_sequence_for_radio_tx(tx, &dto.radio_id)?;
            tx.execute(
                "DELETE FROM local_pending_sends WHERE message_id = ?1;",
                [&message_id[..]],
            )?;
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
            let next_text = refreshed_text.unwrap_or(&existing_text);
            let has_inline_media =
                payload_kind == MessagePayloadKind::Text && has_inline_media_text(next_text);
            let searchable_override = compute_searchable_text_override(payload_kind, next_text);
            let deleted_repeats = tx.execute(
                "DELETE FROM message_repeats WHERE message_id = ?1;",
                [&message_id[..]],
            )?;
            let cleared_repeats = deleted_repeats > 0 || heard_repeats > 0;
            let now_ms = wall_clock_now_ms();
            if status == "failed" {
                tx.execute(
                    "UPDATE messages SET status = 'pending', retry_attempt = 0, max_retry_attempts = 0, ack_code = NULL, round_trip_time = NULL, failure_seen = 0, heard_repeats = 0, text = ?2, has_inline_media = ?3, searchable_text_override = ?4, updated_at_ms = ?5 WHERE id = ?1;",
                    params![
                        &message_id[..],
                        next_text,
                        has_inline_media,
                        searchable_override.as_deref(),
                        now_ms,
                    ],
                )?;
            } else if status == "delivered" {
                tx.execute(
                    "UPDATE messages SET heard_repeats = 0, text = ?2, has_inline_media = ?3, searchable_text_override = ?4, updated_at_ms = ?5 WHERE id = ?1;",
                    params![
                        &message_id[..],
                        next_text,
                        has_inline_media,
                        searchable_override.as_deref(),
                        now_ms,
                    ],
                )?;
            } else {
                tx.execute(
                    "UPDATE messages SET status = 'pending', heard_repeats = 0, text = ?2, has_inline_media = ?3, searchable_text_override = ?4, updated_at_ms = ?5 WHERE id = ?1;",
                    params![
                        &message_id[..],
                        next_text,
                        has_inline_media,
                        searchable_override.as_deref(),
                        now_ms,
                    ],
                )?;
            }
            insert_pending_send_row_tx(tx, dto, seq)?;
            Ok(Some((seq, cleared_repeats)))
        })
    }

    pub fn stage_pending_reaction_send_for_retry(
        &self,
        reaction_id: UuidBytes,
        dto: &PendingSendDto,
    ) -> Result<Option<i64>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((message_id, contact_id, status_raw)) = query_opt(
                tx,
                "SELECT message_id, contact_id, status_raw_value FROM reactions WHERE id = ?1 LIMIT 1;",
                [&reaction_id[..]],
                |r| {
                    Ok((
                        blob_uuid(r, 0)?,
                        opt_blob_uuid(r, 1)?,
                        r.get::<_, i64>(2)?,
                    ))
                },
            )?
            else {
                return Ok(None);
            };
            if status_raw == ReactionStatus::Incoming.as_i64()
                || status_raw == ReactionStatus::OutgoingDelivered.as_i64()
                || (contact_id.is_none() && status_raw == ReactionStatus::OutgoingSent.as_i64())
            {
                return Ok(None);
            }
            let seq = next_sequence_for_radio_tx(tx, &dto.radio_id)?;
            tx.execute(
                "DELETE FROM local_pending_sends WHERE reaction_id = ?1;",
                [&reaction_id[..]],
            )?;
            tx.execute(
                "UPDATE reactions SET status_raw_value = ?2, failure_seen = 0, updated_at_ms = ?3 WHERE id = ?1;",
                params![
                    &reaction_id[..],
                    ReactionStatus::OutgoingPending.as_i64(),
                    wall_clock_now_ms(),
                ],
            )?;
            recompute_message_reaction_summary_tx(tx, message_id)?;
            insert_pending_send_row_tx(tx, dto, seq)?;
            Ok(Some(seq))
        })
    }

    pub fn stage_pending_room_post_for_retry(
        &self,
        room_message_id: UuidBytes,
        dto: &PendingSendDto,
    ) -> Result<Option<i64>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((author_kind, status, ack_code)) = query_opt(
                tx,
                "SELECT author_kind, status, ack_code FROM room_messages WHERE id = ?1 LIMIT 1;",
                [&room_message_id[..]],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<u32>>(2)?,
                    ))
                },
            )?
            else {
                return Ok(None);
            };
            if author_kind != "self_local"
                || status == "received"
                || (status == "sent" && ack_code.is_some())
            {
                return Ok(None);
            }
            let seq = next_sequence_for_radio_tx(tx, &dto.radio_id)?;
            tx.execute(
                "DELETE FROM local_pending_sends WHERE room_message_id = ?1;",
                [&room_message_id[..]],
            )?;
            tx.execute(
                "UPDATE room_messages
                 SET status = 'pending',
                     retry_attempt = 0,
                     max_retry_attempts = 0,
                     ack_code = NULL,
                     round_trip_time = NULL,
                     failure_seen = 0,
                     updated_at_ms = ?2
                 WHERE id = ?1;",
                params![&room_message_id[..], wall_clock_now_ms()],
            )?;
            insert_pending_send_row_tx(tx, dto, seq)?;
            Ok(Some(seq))
        })
    }

    pub fn delete_pending_send(&self, id: UuidBytes) -> Result<(), StorageError> {
        let _ = self.exec_write("DELETE FROM local_pending_sends WHERE id = ?1;", [&id[..]])?;
        Ok(())
    }

    pub fn has_pending_send(&self, message_id: UuidBytes) -> Result<bool, StorageError> {
        self.with_read(|conn| has_pending_send_tx(conn, message_id))
    }

    pub fn has_pending_reaction_send(&self, reaction_id: UuidBytes) -> Result<bool, StorageError> {
        self.with_read(|conn| {
            query_exists(
                conn,
                "SELECT EXISTS(SELECT 1 FROM local_pending_sends WHERE reaction_id = ?1);",
                [&reaction_id[..]],
            )
        })
    }

    pub fn has_pending_room_post_send(
        &self,
        room_message_id: UuidBytes,
    ) -> Result<bool, StorageError> {
        self.with_read(|conn| {
            query_exists(
                conn,
                "SELECT EXISTS(SELECT 1 FROM local_pending_sends WHERE room_message_id = ?1);",
                [&room_message_id[..]],
            )
        })
    }

    pub fn fetch_pending_sends(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<PendingSendDto>, StorageError> {
        self.fetch_pending_sends_where("radio_id = ?1", radio_id)
    }

    pub fn fetch_pending_sends_for_message(
        &self,
        message_id: UuidBytes,
    ) -> Result<Vec<PendingSendDto>, StorageError> {
        self.fetch_pending_sends_where("message_id = ?1", message_id)
    }

    pub fn fetch_pending_sends_for_reaction(
        &self,
        reaction_id: UuidBytes,
    ) -> Result<Vec<PendingSendDto>, StorageError> {
        self.fetch_pending_sends_where("reaction_id = ?1", reaction_id)
    }

    pub fn fetch_pending_sends_for_room_message(
        &self,
        room_message_id: UuidBytes,
    ) -> Result<Vec<PendingSendDto>, StorageError> {
        self.fetch_pending_sends_where("room_message_id = ?1", room_message_id)
    }

    fn fetch_pending_sends_where(
        &self,
        pred: &str,
        id: UuidBytes,
    ) -> Result<Vec<PendingSendDto>, StorageError> {
        let sql = format!(
            "SELECT {PENDING_SEND_COLS} FROM local_pending_sends WHERE {pred} ORDER BY sequence ASC;"
        );
        self.with_read(|conn| query_all(conn, &sql, [&id[..]], map_pending_send_row))
    }

    pub fn prepare_pending_send_attempt(
        &self,
        message_id: UuidBytes,
    ) -> Result<Option<(UuidBytes, i64)>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((ps_id, radio_id, target, is_resend, is_single_attempt, attempt_count)) = query_opt(
                tx,
                "SELECT id, radio_id, kind, message_id, reaction_id, room_message_id, contact_id, channel_id, is_resend, is_single_attempt, attempt_count FROM local_pending_sends WHERE message_id = ?1 AND ack_deadline_ms IS NULL ORDER BY sequence ASC LIMIT 1;",
                [&message_id[..]],
                |r| {
                    let kind: String = r.get(2)?;
                    let target = PendingSendTarget::from_sql(
                        &kind,
                        opt_blob_uuid(r, 3)?,
                        opt_blob_uuid(r, 4)?,
                        opt_blob_uuid(r, 5)?,
                        opt_blob_uuid(r, 6)?,
                        opt_blob_uuid(r, 7)?,
                    )?;
                    Ok((
                        blob_uuid(r, 0)?,
                        blob_uuid(r, 1)?,
                        target,
                        r.get::<_, bool>(8)?,
                        r.get::<_, bool>(9)?,
                        r.get::<_, Option<i64>>(10)?,
                    ))
                },
            )?
            else {
                return Ok(None);
            };
            if matches!(
                target,
                PendingSendTarget::TextSend {
                    destination: PendingSendDestination::Direct(_),
                    ..
                }
            ) && attempt_count == Some(INITIAL_ATTEMPT_COUNT)
                && !is_resend
                && !is_single_attempt
            {
                tx.execute(
                    "UPDATE messages SET status = 'pending' WHERE id = ?1 AND radio_id = ?2 AND status = 'failed';",
                    params![&message_id[..], &radio_id[..]],
                )?;
            }
            let next_count = attempt_count
                .unwrap_or(INITIAL_ATTEMPT_COUNT)
                .saturating_add(1);
            tx.execute(
                "UPDATE local_pending_sends SET attempt_count = ?2 WHERE id = ?1;",
                params![&ps_id[..], next_count],
            )?;
            Ok(Some((ps_id, next_count)))
        })
    }

    pub fn prepare_pending_reaction_attempt(
        &self,
        reaction_id: UuidBytes,
    ) -> Result<Option<(UuidBytes, i64)>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((ps_id, attempt_count)) = query_opt(
                tx,
                "SELECT id, attempt_count FROM local_pending_sends WHERE reaction_id = ?1 AND ack_deadline_ms IS NULL ORDER BY sequence ASC LIMIT 1;",
                [&reaction_id[..]],
                |r| Ok((blob_uuid(r, 0)?, r.get::<_, Option<i64>>(1)?)),
            )?
            else {
                return Ok(None);
            };
            let next_count = attempt_count
                .unwrap_or(INITIAL_ATTEMPT_COUNT)
                .saturating_add(1);
            tx.execute(
                "UPDATE local_pending_sends SET attempt_count = ?2 WHERE id = ?1;",
                params![&ps_id[..], next_count],
            )?;
            Ok(Some((ps_id, next_count)))
        })
    }

    pub fn prepare_pending_room_post_attempt(
        &self,
        room_message_id: UuidBytes,
    ) -> Result<Option<(UuidBytes, i64)>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((ps_id, attempt_count)) = query_opt(
                tx,
                "SELECT id, attempt_count FROM local_pending_sends WHERE room_message_id = ?1 AND ack_deadline_ms IS NULL ORDER BY sequence ASC LIMIT 1;",
                [&room_message_id[..]],
                |r| Ok((blob_uuid(r, 0)?, r.get::<_, Option<i64>>(1)?)),
            )?
            else {
                return Ok(None);
            };
            let next_count = attempt_count
                .unwrap_or(INITIAL_ATTEMPT_COUNT)
                .saturating_add(1);
            tx.execute(
                "UPDATE local_pending_sends SET attempt_count = ?2 WHERE id = ?1;",
                params![&ps_id[..], next_count],
            )?;
            Ok(Some((ps_id, next_count)))
        })
    }
}

fn query_msg_status_tx(
    tx: &Transaction<'_>,
    message_id: UuidBytes,
) -> Result<Option<(i64, bool, MessageStatus)>, StorageError> {
    query_opt(
        tx,
        "SELECT direction_raw_value, channel_id IS NOT NULL, status FROM messages WHERE id = ?1 LIMIT 1;",
        [&message_id[..]],
        |r| {
            let direction: i64 = r.get(0)?;
            let is_channel: bool = r.get(1)?;
            let status_raw: String = r.get(2)?;
            let status = MessageStatus::from_sql(direction, is_channel, &status_raw)?;
            Ok((direction, is_channel, status))
        },
    )
}

pub(crate) const MESSAGE_REPEAT_SELECT_COLS: &str =
    "id, message_id, received_at_ms, path_nodes, path_length, snr, rssi, rx_log_entry_id";

pub(crate) fn map_message_repeat_row(r: &Row<'_>) -> Result<MessageRepeatDto, StorageError> {
    crate::db::row_dto!(r => MessageRepeatDto {
        id: u 0, message_id: u 1, received_at_ms: g 2, path_nodes: g 3, path_length: g 4,
        snr: g 5, rssi: g 6, rx_log_entry_id: ou 7,
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IncomingPathAdmission {
    MissingParent,
    AdoptedCanonical,
    RecordedExtra(i64),
    Unchanged,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct IncomingCanonicalContext {
    pub route_type: Option<i64>,
    pub region_scope: Option<String>,
    pub region_scope_matches: Vec<String>,
}

fn insert_repeat_tx(tx: &Transaction<'_>, dto: &MessageRepeatDto) -> Result<(), StorageError> {
    check_opt_finite(dto.snr, "snr")?;
    let valid_rx_log_id = match dto.rx_log_entry_id {
        Some(rx_id)
            if query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM local_rx_log_entries WHERE id = ?1);",
                [&rx_id[..]],
            )? =>
        {
            Some(rx_id)
        }
        _ => None,
    };
    tx.execute(
        "INSERT OR IGNORE INTO message_repeats (id, message_id, received_at_ms, path_nodes, path_length, snr, rssi, rx_log_entry_id) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8);",
        params![
            &dto.id[..],
            &dto.message_id[..],
            dto.received_at_ms,
            &dto.path_nodes,
            dto.path_length,
            dto.snr,
            dto.rssi,
            valid_rx_log_id.as_ref().map(|b| &b[..]),
        ],
    )?;
    Ok(())
}

fn repeat_exists_for_rx_tx(
    tx: &Transaction<'_>,
    rx_log_entry_id: UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        tx,
        "SELECT EXISTS(SELECT 1 FROM message_repeats WHERE rx_log_entry_id = ?1);",
        [&rx_log_entry_id[..]],
    )
}

#[allow(clippy::too_many_arguments)]
fn record_repeat_and_bump_tx(
    tx: &Transaction<'_>,
    message_id: UuidBytes,
    heard_repeats: i64,
    received_at_ms: i64,
    path_nodes: &[u8],
    path_length: u8,
    snr: Option<f64>,
    rssi: Option<i64>,
    rx_log_entry_id: Option<UuidBytes>,
) -> Result<i64, StorageError> {
    let repeat_id = derive_message_repeat_id(
        &message_id,
        path_length,
        path_nodes,
        received_at_ms,
        rx_log_entry_id.as_ref(),
        heard_repeats,
    );
    insert_repeat_tx(
        tx,
        &MessageRepeatDto {
            id: repeat_id,
            message_id,
            received_at_ms,
            path_nodes: path_nodes.to_vec(),
            path_length,
            snr,
            rssi,
            rx_log_entry_id,
        },
    )?;
    let next_repeats: i64 = tx.query_row(
        "SELECT COUNT(*) FROM message_repeats WHERE message_id = ?1;",
        [&message_id[..]],
        |r| r.get(0),
    )?;
    tx.execute(
        "UPDATE messages SET heard_repeats = ?2 WHERE id = ?1;",
        params![&message_id[..], next_repeats],
    )?;
    Ok(next_repeats)
}

impl SqliteStore {
    pub fn fetch_message_repeats(
        &self,
        message_id: UuidBytes,
    ) -> Result<Vec<MessageRepeatDto>, StorageError> {
        let sql = format!(
            "SELECT {MESSAGE_REPEAT_SELECT_COLS} FROM message_repeats WHERE message_id = ?1 ORDER BY received_at_ms ASC;"
        );
        self.with_read(|conn| query_all(conn, &sql, [&message_id[..]], map_message_repeat_row))
    }

    #[allow(clippy::too_many_arguments)]
    pub fn admit_incoming_path(
        &self,
        message_id: UuidBytes,
        path_nodes: &[u8],
        path_length: u8,
        snr: Option<f64>,
        rssi: Option<i64>,
        received_at_ms: i64,
        rx_log_entry_id: Option<UuidBytes>,
        canonical_context: Option<&IncomingCanonicalContext>,
    ) -> Result<IncomingPathAdmission, StorageError> {
        check_opt_finite(snr, "snr")?;
        let ctx_route = canonical_context
            .and_then(|c| c.route_type)
            .filter(|&v| (0..=3).contains(&v));
        let (has_ctx_region, ctx_region_scope, ctx_matches_json) = match canonical_context {
            Some(ctx) if ctx.region_scope.is_some() || !ctx.region_scope_matches.is_empty() => (
                1_i64,
                ctx.region_scope.as_deref(),
                serde_json::to_string(&ctx.region_scope_matches)?,
            ),
            _ => (0_i64, None, String::from("[]")),
        };
        self.with_write_tx(|tx| {
            let Some((stored_path, stored_rssi, heard_repeats)) = query_opt(tx, "SELECT path_nodes, rssi, heard_repeats FROM messages WHERE id = ?1 LIMIT 1;", [&message_id[..]], |r| Ok((r.get::<_, Option<Vec<u8>>>(0)?, r.get::<_, Option<i64>>(1)?, r.get::<_, i64>(2)?)))? else {
                return Ok(IncomingPathAdmission::MissingParent);
            };
            let Some(existing_path) = stored_path else {
                tx.execute(
                    "UPDATE messages SET path_nodes = ?2, path_length = ?3, rssi = COALESCE(rssi, ?4), route_type_raw_value = CASE WHEN ?5 IS NOT NULL AND (route_type_raw_value IS NULL OR route_type_raw_value < 0) THEN ?5 ELSE route_type_raw_value END, region_scope = CASE WHEN ?6 != 0 AND region_scope IS NULL AND (region_scope_matches_json IS NULL OR region_scope_matches_json = '[]') THEN ?7 ELSE region_scope END, region_scope_matches_json = CASE WHEN ?6 != 0 AND region_scope IS NULL AND (region_scope_matches_json IS NULL OR region_scope_matches_json = '[]') THEN ?8 ELSE region_scope_matches_json END WHERE id = ?1;",
                    params![&message_id[..], path_nodes, path_length, rssi, ctx_route, has_ctx_region, ctx_region_scope, &ctx_matches_json],
                )?;
                return Ok(IncomingPathAdmission::AdoptedCanonical);
            };
            if existing_path == path_nodes {
                if stored_rssi.is_none() && rssi.is_some() {
                    tx.execute(
                        "UPDATE messages SET rssi = ?2 WHERE id = ?1;",
                        params![&message_id[..], rssi],
                    )?;
                }
                return Ok(IncomingPathAdmission::Unchanged);
            }
            if let Some(rx_id) = rx_log_entry_id
                && repeat_exists_for_rx_tx(tx, rx_id)?
            {
                return Ok(IncomingPathAdmission::Unchanged);
            }
            if query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM message_repeats WHERE message_id = ?1 AND path_nodes = ?2);",
                params![&message_id[..], path_nodes],
            )? {
                return Ok(IncomingPathAdmission::Unchanged);
            }
            let next_repeats = record_repeat_and_bump_tx(
                tx,
                message_id,
                heard_repeats,
                received_at_ms,
                path_nodes,
                path_length,
                snr,
                rssi,
                rx_log_entry_id,
            )?;
            Ok(IncomingPathAdmission::RecordedExtra(next_repeats))
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn admit_sent_echo(
        &self,
        message_id: UuidBytes,
        expected_timestamp: u32,
        received_at_ms: i64,
        path_nodes: &[u8],
        path_length: u8,
        snr: Option<f64>,
        rssi: Option<i64>,
        rx_log_entry_id: Option<UuidBytes>,
    ) -> Result<Option<i64>, StorageError> {
        check_opt_finite(snr, "snr")?;
        self.with_write_tx(|tx| {
            let Some((stored_ts, heard_repeats)) = query_opt(
                tx,
                "SELECT timestamp, heard_repeats FROM messages WHERE id = ?1 LIMIT 1;",
                [&message_id[..]],
                |r| Ok((r.get::<_, u32>(0)?, r.get::<_, i64>(1)?)),
            )?
            else {
                return Err(StorageError::MessageNotFound);
            };
            if stored_ts != expected_timestamp {
                return Ok(None);
            }
            if let Some(rx_id) = rx_log_entry_id
                && repeat_exists_for_rx_tx(tx, rx_id)?
            {
                return Ok(None);
            }
            if path_length != meshcore::INBOUND_DIRECT_PATH_LEN_SENTINEL
                && query_exists(
                    tx,
                    "SELECT EXISTS(SELECT 1 FROM message_repeats WHERE message_id = ?1 AND path_nodes = ?2 AND path_length != ?3);",
                    params![
                        &message_id[..],
                        path_nodes,
                        i64::from(meshcore::INBOUND_DIRECT_PATH_LEN_SENTINEL),
                    ],
                )?
            {
                return Ok(None);
            }
            Ok(Some(record_repeat_and_bump_tx(
                tx,
                message_id,
                heard_repeats,
                received_at_ms,
                path_nodes,
                path_length,
                snr,
                rssi,
                rx_log_entry_id,
            )?))
        })
    }

    pub fn prepare_channel_message_resend(
        &self,
        id: UuidBytes,
        timestamp: u32,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            if !query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM messages WHERE id = ?1);",
                [&id[..]],
            )? {
                return Err(StorageError::MessageNotFound);
            }
            tx.execute(
                "DELETE FROM message_repeats WHERE message_id = ?1;",
                [&id[..]],
            )?;
            tx.execute(
                "UPDATE messages SET timestamp = ?2, heard_repeats = 0 WHERE id = ?1;",
                params![&id[..], timestamp],
            )?;
            Ok(())
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct FailedSendConversationKeys {
    pub contact_ids: BTreeSet<UuidBytes>,
    pub channel_ids: BTreeSet<UuidBytes>,
    pub room_membership_ids: BTreeSet<UuidBytes>,
    pub unseen_failed_dm_count: i64,
    pub newest_failed_dm_repeats_heard: i64,
    pub newest_failed_dm_contact_id: Option<UuidBytes>,
}

impl SqliteStore {
    pub fn set_contact_read_state(
        &self,
        contact_id: UuidBytes,
        is_read: bool,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let changed = if is_read {
                mark_contact_read_tx(tx, &contact_id)?
            } else {
                tx.execute(
                    "UPDATE contacts SET has_unread_reminder = 1 WHERE id = ?1;",
                    [&contact_id[..]],
                )?
            };
            if changed == 0 {
                return Err(StorageError::ContactNotFound);
            }
            Ok(())
        })
    }

    pub fn set_channel_read_state(
        &self,
        channel_id: UuidBytes,
        is_read: bool,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let changed = if is_read {
                mark_channel_read_tx(tx, &channel_id)?
            } else {
                tx.execute(
                    "UPDATE channels SET has_unread_reminder = 1 WHERE id = ?1;",
                    [&channel_id[..]],
                )?
            };
            if changed == 0 {
                return Err(StorageError::ChannelNotFound);
            }
            Ok(())
        })
    }

    pub fn fetch_failed_send_conversation_keys(
        &self,
        radio_id: UuidBytes,
    ) -> Result<FailedSendConversationKeys, StorageError> {
        self.with_read_tx(|tx| fetch_failed_send_conversation_keys_conn(tx, radio_id))
    }

    pub fn mark_failed_sends_seen_for_contact(
        &self,
        contact_id: UuidBytes,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "UPDATE messages
                 SET failure_seen = 1
                 WHERE contact_id = ?1
                   AND status = 'failed'
                   AND direction_raw_value = 1
                   AND failure_seen = 0;",
                [&contact_id[..]],
            )?;
            mark_failed_reactions_seen_for_contact_tx(tx, contact_id)?;
            Ok(())
        })
    }

    pub fn mark_failed_sends_seen_for_channel(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "UPDATE messages
                 SET failure_seen = 1
                 WHERE channel_id = ?1
                   AND radio_id = ?2
                   AND status = 'failed'
                   AND direction_raw_value = 1
                   AND failure_seen = 0;",
                params![&channel_id[..], &radio_id[..]],
            )?;
            mark_failed_reactions_seen_for_channel_tx(tx, radio_id, channel_id)?;
            Ok(())
        })
    }
}

pub(crate) type LastMessageMap = BTreeMap<UuidBytes, MessageDto>;

pub(crate) fn fetch_last_single_messages_conn(
    conn: &Connection,
    radio_id: UuidBytes,
    contact_ids: &[UuidBytes],
    channel_ids: &[UuidBytes],
) -> Result<(LastMessageMap, LastMessageMap), StorageError> {
    let dm_sql = message_select_no_preview!(
        "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"
    );
    let dm_map = query_last_messages(
        conn,
        dm_sql,
        contact_ids.iter().map(|&cid| {
            (
                cid,
                [
                    Value::Blob(cid.to_vec()),
                    Value::Blob(radio_id.to_vec()),
                    Value::Integer(1),
                ],
            )
        }),
    )?;
    let dm_previews = dm_map
        .into_iter()
        .filter_map(|(k, mut v)| v.pop().map(|m| (k, m)))
        .collect();

    let ch_sql = message_select_no_preview!(
        "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"
    );
    let ch_map = query_last_messages(
        conn,
        ch_sql,
        channel_ids.iter().map(|&cid| {
            (
                cid,
                [
                    Value::Blob(cid.to_vec()),
                    Value::Blob(radio_id.to_vec()),
                    Value::Integer(1),
                ],
            )
        }),
    )?;
    let ch_previews = ch_map
        .into_iter()
        .filter_map(|(k, mut v)| v.pop().map(|m| (k, m)))
        .collect();
    Ok((dm_previews, ch_previews))
}

pub(crate) fn fetch_failed_send_conversation_keys_conn(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
) -> Result<FailedSendConversationKeys, StorageError> {
    let (mut contact_ids, mut channel_ids) = (BTreeSet::new(), BTreeSet::new());
    let mut unseen_failed_dm_count = 0i64;
    let mut newest_failed_dm: Option<(i64, i64, UuidBytes)> = None;
    for (cid, ch_id, heard_repeats, created_at_ms) in query_all(
        tx,
        "SELECT contact_id, channel_id, heard_repeats, created_at_ms
         FROM messages
         WHERE radio_id = ?1
           AND status = 'failed'
           AND direction_raw_value = 1
           AND failure_seen = 0
         ORDER BY created_at_ms DESC;",
        [&radio_id[..]],
        |r| {
            Ok((
                opt_blob_uuid(r, 0)?,
                opt_blob_uuid(r, 1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, i64>(3)?,
            ))
        },
    )? {
        if let Some(contact_id) = cid {
            contact_ids.insert(contact_id);
            if newest_failed_dm.is_none_or(|(ts, _, _)| created_at_ms > ts) {
                newest_failed_dm = Some((created_at_ms, heard_repeats, contact_id));
            }
            unseen_failed_dm_count += 1;
        }
        channel_ids.extend(ch_id);
    }
    for (contact_id, received_at_ms) in fetch_failed_unseen_dm_reactions_tx(tx, radio_id)? {
        contact_ids.insert(contact_id);
        if newest_failed_dm.is_none_or(|(ts, _, _)| received_at_ms > ts) {
            newest_failed_dm = Some((received_at_ms, 0, contact_id));
        }
        unseen_failed_dm_count += 1;
    }
    channel_ids.extend(fetch_failed_unseen_channel_reactions_tx(tx, radio_id)?);
    let room_membership_ids = fetch_failed_room_membership_ids_tx(tx, radio_id)?;
    let (newest_failed_dm_repeats_heard, newest_failed_dm_contact_id) = match newest_failed_dm {
        Some((_, repeats, cid)) => (repeats, Some(cid)),
        None => (0, None),
    };
    Ok(FailedSendConversationKeys {
        contact_ids,
        channel_ids,
        room_membership_ids,
        unseen_failed_dm_count,
        newest_failed_dm_repeats_heard,
        newest_failed_dm_contact_id,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::db::StoragePaths;
    use crate::store::{PendingSendDestination, PendingSendDto, PendingSendTarget};
    use meshcore::{ContactFlags, ContactType, MeshContact, MeshPath};
    use tempfile::TempDir;

    fn test_store() -> (TempDir, SqliteStore, UuidBytes, UuidBytes) {
        let dir = tempfile::tempdir().unwrap();
        let store = SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap();
        let radio_id = [0x11; 16];
        store
            .with_write_tx(|tx| {
                tx.execute(
                    "INSERT INTO radios (radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy) VALUES (?1,?2,'Radio',14,'v1.19.0','Test','2026',100,8,910525,62500,11,5,20,20,0.0,0.0,0,0,0,0,0,0);",
                    params![&radio_id[..], &[0xAAu8; 32][..]],
                )?;
                Ok(())
            })
            .unwrap();
        let contact = MeshContact {
            public_key: [0xBB; 32],
            contact_type: ContactType::Chat,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: "Alice".into(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };
        let (contact_id, _) = store.save_contact_from_frame(radio_id, &contact).unwrap();
        (dir, store, radio_id, contact_id)
    }

    fn make_dm(id: UuidBytes, radio_id: UuidBytes, contact_id: UuidBytes) -> MessageDto {
        MessageDto {
            ack_code: None,
            admitted_seq: 0,
            channel_id: None,
            contact_id: Some(contact_id),
            contains_self_mention: false,
            created_at_ms: 1_700_000_000_000,
            deduplication_key: None,
            direction: MESSAGE_DIRECTION_OUTGOING,
            failure_seen: false,
            has_inline_media: false,
            has_wire_send_time: true,
            heard_repeats: 0,
            id,
            link_preview_fetched: false,
            link_preview_icon_data: None,
            link_preview_image_data: None,
            link_preview_title: None,
            link_preview_url: None,
            max_retry_attempts: 0,
            media_blob: None,
            media_sha256: None,
            mention_seen: false,
            path_length: 0,
            path_nodes: None,
            payload_kind: MessagePayloadKind::Text,
            radio_id,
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
            sender_node_name: None,
            sender_timestamp: None,
            snr: None,
            sort_date_ms: 1_700_000_000_000,
            status: MessageStatus::DmOutgoing(DmDeliveryStatus::Pending),
            text: "hello".into(),
            text_type: 0,
            timestamp: 1_700_000_000,
            timestamp_corrected: false,
            transport_raw_value: Some(0),
            updated_at_ms: 0,
        }
    }

    #[test]
    fn pending_send_transmitted_ack_state_and_late_failed_to_delivered_roundtrip() {
        let (_dir, store, radio_id, contact_id) = test_store();
        let mid = [0x31; 16];
        let ps_id = [0x41; 16];
        store
            .save_message(&make_dm(mid, radio_id, contact_id))
            .unwrap();
        let row = PendingSendDto {
            id: ps_id,
            radio_id,
            target: PendingSendTarget::TextSend {
                message_id: mid,
                destination: PendingSendDestination::Direct(contact_id),
            },
            is_resend: false,
            is_single_attempt: false,
            is_transmitted: false,
            message_text: String::new(),
            message_timestamp: 0,
            local_node_name: None,
            sequence: 0,
            enqueued_at_ms: 1_700_000_000_000,
            attempt_count: Some(INITIAL_ATTEMPT_COUNT),
            next_wire_attempt: 0,
            ack_codes: None,
            ack_sent_at_ms: None,
            ack_deadline_ms: None,
        };
        store.insert_pending_send_assigning_sequence(&row).unwrap();

        let (prepared_id, bumps) = store.prepare_pending_send_attempt(mid).unwrap().unwrap();
        assert_eq!((prepared_id, bumps), (ps_id, 1));
        let before_tx = &store.fetch_pending_sends_for_message(mid).unwrap()[0];
        assert!(!before_tx.is_transmitted);
        assert_eq!(before_tx.attempt_count, Some(1));

        assert!(
            store
                .reset_untransmitted_pending_send_attempt(ps_id)
                .unwrap()
        );
        let after_reset = &store.fetch_pending_sends_for_message(mid).unwrap()[0];
        assert!(!after_reset.is_transmitted);
        assert_eq!(after_reset.attempt_count, Some(0));

        let (_, bumps2) = store.prepare_pending_send_attempt(mid).unwrap().unwrap();
        assert_eq!(bumps2, 1);
        assert!(store.mark_pending_send_transmitted(ps_id).unwrap());
        assert!(
            !store
                .reset_untransmitted_pending_send_attempt(ps_id)
                .unwrap()
        );

        let codes = vec![vec![1, 2, 3, 4], vec![5, 6, 7, 8]];
        assert!(
            store
                .update_pending_send_ack_state(
                    ps_id,
                    2,
                    Some(&codes),
                    Some(1_700_000_001_000),
                    Some(1_700_000_009_000),
                )
                .unwrap()
        );
        let ack_row = &store.fetch_pending_sends_for_message(mid).unwrap()[0];
        assert!(ack_row.is_transmitted);
        assert_eq!(ack_row.next_wire_attempt, 2);
        assert_eq!(ack_row.ack_codes.as_deref(), Some(codes.as_slice()));
        assert_eq!(ack_row.ack_sent_at_ms, Some(1_700_000_001_000));
        assert_eq!(ack_row.ack_deadline_ms, Some(1_700_000_009_000));
        assert!(store.prepare_pending_send_attempt(mid).unwrap().is_none());

        assert!(
            store
                .clear_pending_send_ack_deadline_for_retry(ps_id, 2, Some(&codes))
                .unwrap()
        );
        let retry_row = &store.fetch_pending_sends_for_message(mid).unwrap()[0];
        assert!(!retry_row.is_transmitted);
        assert_eq!(retry_row.next_wire_attempt, 2);
        assert_eq!(retry_row.ack_codes.as_deref(), Some(codes.as_slice()));
        assert_eq!(retry_row.ack_sent_at_ms, None);
        assert_eq!(retry_row.ack_deadline_ms, None);

        store.delete_pending_send(ps_id).unwrap();
        let failed = store
            .update_message_status_unless_delivered_with_reaction(
                mid,
                MessageStatus::DmOutgoing(DmDeliveryStatus::Failed),
            )
            .unwrap();
        assert!(failed.updated);

        let _ = store
            .update_message_ack(mid, 0x0403_0201, DmDeliveryStatus::Sent, None)
            .unwrap();
        assert_eq!(
            store.fetch_message(mid).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
        );

        let _ = store
            .update_message_ack(mid, 0x0403_0201, DmDeliveryStatus::Delivered, Some(145))
            .unwrap();
        let delivered = store.fetch_message(mid).unwrap().unwrap();
        assert_eq!(
            delivered.status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Delivered)
        );
        assert_eq!(delivered.ack_code, Some(0x0403_0201));
        assert_eq!(delivered.round_trip_time, Some(145));
    }
}
