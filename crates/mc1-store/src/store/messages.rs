use crate::backup::dto::{
    ContactDto, DmDeliveryStatus, MessageDto, MessagePayloadKind, MessageRepeatDto, MessageStatus,
    ReactionDto, ReactionStatus,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{
    SqliteStore, blob_prefix_upper_bound, query_all, query_exists, query_opt, sql_placeholders,
};
use crate::error::StorageError;
use crate::store::{
    CHUNK_BIND_LIMIT, PendingSendDestination, PendingSendDto, PendingSendTarget, TextRulesKind,
    TextRulesPreference, blob_uuid,
    channels::mark_channel_read_tx,
    check_finite, check_opt_finite, clamp_sql_limit,
    contacts::{mark_contact_read_tx, query_contact_without_avatar_by_id_conn},
    next_admitted_seq_tx, opt_blob_uuid,
    reactions::{
        ReactionAdmission, admit_reaction_tx, fetch_failed_unseen_channel_reactions_tx,
        fetch_failed_unseen_dm_reactions_tx, mark_failed_reactions_seen_for_channel_tx,
        mark_failed_reactions_seen_for_contact_tx,
    },
    rooms::fetch_failed_room_membership_ids_tx,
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
use meshcore::encode_hex_upper;
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params, types::Value};
use sha2::{Digest, Sha256};
use std::borrow::Cow;
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::io::{self, ErrorKind};

pub const MESSAGE_DIRECTION_INCOMING: i64 = 0;
pub const MESSAGE_DIRECTION_OUTGOING: i64 = 1;

pub(crate) const MESSAGE_INSERT_COLS: &str = concat!(
    "admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at, sort_date, ",
    "direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, ",
    "rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, ",
    "round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ",
    "deduplication_key, link_preview_url, link_preview_title, ",
    "contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, ",
    "reaction_summary, route_type_raw_value, ",
    "region_scope, region_scope_matches_json, transport_raw_value, payload_kind, media_blob, ",
    "has_wire_send_time, has_inline_media, searchable_text_override"
);

pub(crate) const MESSAGE_STAGE_COLS: &str = concat!(
    "id, radio_id, contact_id, channel_id, text, timestamp, created_at, sort_date, ",
    "direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, ",
    "rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, ",
    "round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ",
    "deduplication_key, link_preview_url, link_preview_title, ",
    "contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, ",
    "reaction_summary, reaction_target_message_id, reaction_sender_name, route_type_raw_value, ",
    "region_scope, region_scope_matches_json, transport_raw_value, payload_kind, media_blob, ",
    "has_wire_send_time, has_inline_media, searchable_text_override, is_read, legacy_channel_index"
);

macro_rules! message_select_cols {
    ($extra:literal, $tail:literal) => {
        concat!(
            "SELECT admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at, sort_date, ",
            "direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, ",
            "rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, ",
            "round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ",
            "deduplication_key, link_preview_url, link_preview_title, ",
            "contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, ",
            "reaction_summary, route_type_raw_value, ",
            "region_scope, region_scope_matches_json, transport_raw_value, payload_kind, media_blob, ",
            "has_wire_send_time, has_inline_media",
            $extra,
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

const PENDING_SEND_COLS: &str = "id, radio_id, kind, message_id, reaction_id, room_message_id, contact_id, channel_id, is_resend, is_single_attempt, message_text, message_timestamp, local_node_name, sequence, enqueued_at, attempt_count, next_wire_attempt, ack_codes, ack_sent_at, ack_deadline";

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
    crate::db::row_dto!(row => MessageDto {
        admitted_seq: g 0, id: u 1, radio_id: u 2, contact_id: ou 3, channel_id = channel_id,
        text: g 5, timestamp: g 6, created_at: g 7, sort_date: g 8, direction = direction,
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
        media_blob: g 39, has_wire_send_time: g 40, has_inline_media: g 41,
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
        $m:expr,
        $ts:expr,
        $sort:expr,
        $dk:expr,
        $route:expr,
        $matches:expr,
        $transport:expr,
        $payload_kind:expr,
        $has_inline_media:expr,
        $searchable_override:expr $(,)?
    ) => {
        params![
            $admitted_seq,
            &$m.id[..],
            &$m.radio_id[..],
            $m.contact_id.as_ref().map(|b| &b[..]),
            $m.channel_id.as_ref().map(|b| &b[..]),
            &$m.text,
            $ts,
            $m.created_at,
            $sort,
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
            $m.media_blob.as_deref(),
            $m.has_wire_send_time,
            $has_inline_media,
            $searchable_override,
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

fn fetch_channel_canonical_secret_tx(
    tx: &Transaction<'_>,
    channel_id: UuidBytes,
) -> Result<Option<[u8; 16]>, StorageError> {
    let raw: Option<Vec<u8>> = tx
        .query_row(
            "SELECT canonical_secret FROM channels WHERE id = ?1 LIMIT 1;",
            [&channel_id[..]],
            |r| r.get(0),
        )
        .optional()?;
    Ok(raw.and_then(|bytes| bytes.try_into().ok()))
}

fn resolve_message_dedup_key_tx(
    tx: &Transaction<'_>,
    dto: &MessageDto,
    payload_kind: MessagePayloadKind,
    effective_ts: u32,
) -> Result<Option<String>, StorageError> {
    if dto.direction == MESSAGE_DIRECTION_OUTGOING && payload_kind == MessagePayloadKind::Text {
        return Ok(None);
    }
    if let Some(existing) = dto.deduplication_key.as_deref() {
        return Ok(Some(existing.to_owned()));
    }
    let wire_sender_ts = dto.sender_timestamp.unwrap_or(effective_ts);
    if let Some(channel_id) = dto.channel_id {
        let Some(secret) = fetch_channel_canonical_secret_tx(tx, channel_id)? else {
            return Ok(None);
        };
        return match payload_kind {
            MessagePayloadKind::Text => Ok(Some(channel_text_dedup_key(
                &secret,
                wire_sender_ts,
                dto.sender_node_name.as_deref(),
                &dto.text,
            ))),
            MessagePayloadKind::McoImage => {
                if let Some(raw) = dto.media_blob.as_deref() {
                    Ok(Some(channel_datagram_dedup_key(
                        &secret,
                        MCO_IMAGE_APP_DATA_TYPE,
                        raw,
                    )))
                } else if let Some((data_type, raw)) = classify_channel_datagram_for_transport(
                    MessageTransport::ChannelDataMcoImage,
                    &dto.text,
                    effective_ts,
                    dto.sender_timestamp,
                    dto.sender_node_name.as_deref(),
                ) {
                    Ok(Some(channel_datagram_dedup_key(&secret, data_type, &raw)))
                } else {
                    Ok(None)
                }
            }
            MessagePayloadKind::MeshSeq => {
                if let Some(raw) = dto.media_blob.as_deref() {
                    Ok(Some(channel_datagram_dedup_key(
                        &secret,
                        MESH_SEQ_APP_DATA_TYPE,
                        raw,
                    )))
                } else if let Some((data_type, raw)) = classify_channel_datagram_for_transport(
                    MessageTransport::ChannelDataMeshSeq,
                    &dto.text,
                    effective_ts,
                    dto.sender_timestamp,
                    dto.sender_node_name.as_deref(),
                ) {
                    Ok(Some(channel_datagram_dedup_key(&secret, data_type, &raw)))
                } else {
                    Ok(None)
                }
            }
        };
    }
    if let Some(prefix) = dto
        .sender_key_prefix
        .as_deref()
        .and_then(|p| <[u8; DM_SENDER_PREFIX_LEN]>::try_from(p).ok())
    {
        return Ok(Some(direct_message_dedup_key(
            &prefix,
            wire_sender_ts,
            dto.text_type,
            &dto.text,
        )));
    }
    Ok(None)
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
    check_finite(dto.created_at, "created_at")?;
    check_finite(dto.sort_date, "sort_date")?;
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
        dto.created_at.clamp(0.0, f64::from(u32::MAX)) as u32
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
        resolve_message_dedup_key_tx(tx, dto, effective_payload_kind, effective_ts)?;
    let matches_json = serde_json::to_string(&dto.region_scope_matches)?;
    tx.execute(
        "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at, sort_date, direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id, round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key, link_preview_url, link_preview_title, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary, route_type_raw_value, region_scope, region_scope_matches_json, transport_raw_value, payload_kind, media_blob, has_wire_send_time, has_inline_media, searchable_text_override) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40,?41,?42,?43);",
        message_params!(
            admitted_seq,
            dto,
            effective_ts,
            dto.sort_date,
            effective_dedup.as_deref(),
            dto.route_type.map(i64::from),
            &matches_json,
            effective_transport.as_i64(),
            effective_payload_kind.as_sql_str(),
            has_inline_media,
            searchable_override.as_deref(),
        ),
    )?;
    Ok(admitted_seq)
}

impl SqliteStore {
    pub fn save_message(&self, dto: &MessageDto) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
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
            "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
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
            "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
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
                    "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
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
                    "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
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
                message_select_no_preview!("WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"),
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
        let _ = self.exec_write(
            "UPDATE messages SET mention_seen = 1 WHERE id = ?1;",
            [&message_id[..]],
        )?;
        Ok(())
    }

    pub fn mark_direct_mentions_seen_returning_ids(
        &self,
        contact_id: UuidBytes,
    ) -> Result<Vec<UuidBytes>, StorageError> {
        self.with_write_tx(|tx| {
            mark_mentions_seen_tx(tx, DIRECT_UNSEEN_MENTIONS_WHERE, [&contact_id[..]])
        })
    }

    pub fn mark_channel_mentions_seen_returning_ids(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
    ) -> Result<Vec<UuidBytes>, StorageError> {
        self.with_write_tx(|tx| {
            mark_mentions_seen_tx(
                tx,
                CHANNEL_UNSEEN_MENTIONS_WHERE,
                params![&channel_id[..], &radio_id[..]],
            )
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
        let _ = self.exec_write(
            "UPDATE messages SET deduplication_key = ?2 WHERE id = ?1;",
            params![&id[..], deduplication_key],
        )?;
        Ok(())
    }

    pub fn update_message_media_blob_and_dedup_key(
        &self,
        id: UuidBytes,
        media_blob: &[u8],
        deduplication_key: &str,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE messages SET media_blob = ?2, deduplication_key = ?3 WHERE id = ?1;",
            params![&id[..], media_blob, deduplication_key],
        )?;
        Ok(())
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
            if (prev_status.is_delivered() || prev_status.is_failed()) && next_status != prev_status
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

fn newest_visible_sort_date_tx(
    tx: &Transaction<'_>,
    sql: &str,
    params: impl rusqlite::Params,
) -> Result<Option<f64>, StorageError> {
    query_opt(tx, sql, params, |r| Ok(r.get::<_, f64>(0)?))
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
                }
                if let Some(cid) = contact_id {
                    let newest = newest_visible_sort_date_tx(
                        tx,
                        "SELECT sort_date FROM messages WHERE contact_id = ?1 AND channel_id IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT 1;",
                        [&cid[..]],
                    )?;
                    tx.execute("UPDATE contacts SET last_message_date = ?2 WHERE id = ?1;", params![&cid[..], newest])?;
                    touched_contact = true;
                }
                if let Some(ch_id) = channel_id {
                    let newest = newest_visible_sort_date_tx(
                        tx,
                        "SELECT sort_date FROM messages WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT 1;",
                        params![&ch_id[..], &radio_id[..]],
                    )?;
                    tx.execute("UPDATE channels SET last_message_date = ?2 WHERE id = ?1;", params![&ch_id[..], newest])?;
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
                message_select_no_preview!("WHERE contact_id = ?1 AND +channel_id IS NULL AND direction_raw_value = ?2 AND EXISTS (SELECT 1 FROM contacts c WHERE c.id = ?1 AND c.radio_id = messages.radio_id AND (c.last_read_watermark IS NULL OR messages.admitted_seq > c.last_read_watermark)) ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT 1;"),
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
                message_select_no_preview!("WHERE channel_id = ?1 AND radio_id = ?2 AND timestamp = ?3 AND direction_raw_value = ?4 AND text = ?5 ORDER BY created_at DESC LIMIT 1;"),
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
                 ORDER BY m.created_at DESC LIMIT 1;",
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
) -> Result<Option<MessageDto>, StorageError> {
    let Some(prefix) = incoming.sender_key_prefix.as_deref() else {
        return Ok(None);
    };
    let Ok(prefix6) = <[u8; DM_SENDER_PREFIX_LEN]>::try_from(prefix) else {
        return Ok(None);
    };
    let body = incoming.text.as_bytes();
    let computed_key;
    let lookup_key = match incoming.deduplication_key.as_deref() {
        Some(key) => key,
        None => {
            computed_key = direct_message_dedup_key(
                &prefix6,
                wire_timestamp,
                incoming.text_type,
                &incoming.text,
            );
            &computed_key
        }
    };

    if let Some(saved) = query_opt(
        tx,
        message_select_no_preview!("WHERE deduplication_key = ?1 AND radio_id = ?2 LIMIT 1;"),
        params![lookup_key, &incoming.radio_id[..]],
        map_message_row,
    )? {
        let saved_wire_ts = saved
            .sender_timestamp
            .or_else(|| (!saved.timestamp_corrected).then_some(saved.timestamp));
        if saved.direction == MESSAGE_DIRECTION_INCOMING
            && saved.channel_id.is_none()
            && saved
                .sender_key_prefix
                .as_deref()
                .is_none_or(|p| p == prefix)
            && saved.text_type == incoming.text_type
            && saved_wire_ts == Some(wire_timestamp)
            && saved.text.as_bytes() == body
        {
            return Ok(Some(saved));
        }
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
                "SELECT id, text, sort_date, sender_key_prefix, deduplication_key, admitted_seq, contains_self_mention, mention_seen FROM messages WHERE radio_id = ?1 AND contact_id IS NULL AND channel_id IS NULL AND direction_raw_value = ?2;",
                params![&radio_id[..], MESSAGE_DIRECTION_INCOMING],
                |r| {
                    Ok((
                        blob_uuid(r, 0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, f64>(2)?,
                        r.get::<_, Option<Vec<u8>>>(3)?,
                        r.get::<_, Option<String>>(4)?,
                        r.get::<_, i64>(5)?,
                        r.get::<_, bool>(6)?,
                        r.get::<_, bool>(7)?,
                    ))
                },
            )?;
            if orphans.is_empty() {
                return Ok(BTreeMap::new());
            }

            let mut existing_contacts: BTreeMap<UuidBytes, (bool, Option<f64>, Option<i64>)> =
                BTreeMap::new();
            for chunk in contacts.chunks(CHUNK_BIND_LIMIT.saturating_sub(1)) {
                let sql = format!(
                    "SELECT id, is_blocked, last_message_date, last_read_watermark FROM contacts WHERE radio_id = ?1 AND id IN ({});",
                    sql_placeholders(chunk.len(), 2)
                );
                let mut vals = Vec::with_capacity(1 + chunk.len());
                vals.push(Value::Blob(radio_id.to_vec()));
                vals.extend(chunk.iter().map(|(cid, _)| Value::Blob(cid.to_vec())));
                for (cid, is_blocked, last_date, watermark) in query_all(
                    tx,
                    &sql,
                    rusqlite::params_from_iter(vals),
                    |r| {
                        Ok((
                            blob_uuid(r, 0)?,
                            r.get::<_, bool>(1)?,
                            r.get::<_, Option<f64>>(2)?,
                            r.get::<_, Option<i64>>(3)?,
                        ))
                    },
                )? {
                    existing_contacts.insert(cid, (is_blocked, last_date, watermark));
                }
            }
            if existing_contacts.is_empty() {
                return Ok(BTreeMap::new());
            }

            let prefix_lens: BTreeSet<usize> = orphans
                .iter()
                .filter_map(|o| o.3.as_deref().filter(|p| !p.is_empty()).map(<[u8]>::len))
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

            let (mut adopted, mut newest_date, mut unread_adds, mut mention_adds) = (
                BTreeMap::<UuidBytes, usize>::new(),
                BTreeMap::<UuidBytes, f64>::new(),
                BTreeMap::<UuidBytes, i64>::new(),
                BTreeMap::<UuidBytes, i64>::new(),
            );
            let mut upd_msg = tx.prepare("UPDATE messages SET contact_id = ?2 WHERE id = ?1;")?;
            let mut del_dup = tx.prepare("DELETE FROM messages WHERE id = ?1;")?;
            let mut has_dup = tx.prepare("SELECT EXISTS(SELECT 1 FROM messages WHERE radio_id = ?1 AND deduplication_key = ?2 AND id != ?3);")?;
            let mut seen_dedups = HashSet::new();
            for (msg_id, text, sort_date, prefix_opt, dedup_opt, admitted_seq, has_mention, mention_seen) in orphans {
                let Some(prefix) = prefix_opt.as_deref().filter(|p| !p.is_empty()) else { continue };
                let Some(Some(cid)) = by_prefix.get(&prefix.len()).and_then(|m| m.get(prefix)).copied() else { continue };
                let Some(&(_, _, watermark)) = existing_contacts.get(&cid) else { continue };
                if let Some(dedup) = dedup_opt {
                    let already_present = !seen_dedups.insert(dedup.clone())
                        || has_dup.query_row(params![&radio_id[..], &dedup, &msg_id[..]], |r| r.get::<_, bool>(0))?;
                    if already_present {
                        del_dup.execute([&msg_id[..]])?;
                        continue;
                    }
                }
                upd_msg.execute(params![&msg_id[..], &cid[..]])?;
                *adopted.entry(cid).or_insert(0) += 1;
                if !is_reaction_text(&text, true) {
                    newest_date.entry(cid).and_modify(|c| *c = c.max(sort_date)).or_insert(sort_date);
                    if watermark.is_none_or(|wm| admitted_seq > wm) {
                        *unread_adds.entry(cid).or_insert(0) += 1;
                    }
                    if has_mention && !mention_seen { *mention_adds.entry(cid).or_insert(0) += 1; }
                }
            }
            drop(upd_msg);
            drop(del_dup);
            drop(has_dup);

            let mut upd_date = tx.prepare("UPDATE contacts SET last_message_date = ?2 WHERE id = ?1;")?;
            let mut upd_counts = tx.prepare("UPDATE contacts SET unread_count = unread_count + ?2, unread_mention_count = unread_mention_count + ?3 WHERE id = ?1;")?;
            for &cid in adopted.keys() {
                let &(is_blocked, prev_date, _) = &existing_contacts[&cid];
                if let Some(&newest) = newest_date.get(&cid) {
                    upd_date.execute(params![&cid[..], prev_date.map_or(newest, |o| o.max(newest))])?;
                }
                if !is_blocked {
                    let u_add = unread_adds.get(&cid).copied().unwrap_or(0);
                    let m_add = mention_adds.get(&cid).copied().unwrap_or(0);
                    if u_add > 0 || m_add > 0 {
                        upd_counts.execute(params![&cid[..], u_add, m_add])?;
                    }
                }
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
        check_finite(message.created_at, "created_at")?;
        self.with_write_tx(|tx| {
            let contact = if let Some(captured) = captured_contact {
                let Some(dto) = fetch_current_dm_contact_tx(tx, captured, message.radio_id)? else {
                    return Ok((DirectMessageAdmission::Discarded, false));
                };
                Some(dto)
            } else {
                None
            };

            let wire_timestamp = message.sender_timestamp.unwrap_or(message.timestamp);
            if let Some(saved) = saved_direct_message_tx(tx, message, wire_timestamp)? {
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
                            arrived_at: message.created_at,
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
                let admitted_seq = insert_message_tx(tx, message)?;
                tx.execute(
                    "UPDATE contacts SET last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?2 THEN ?2 ELSE last_message_date END WHERE id = ?1;",
                    params![&current.id[..], message.created_at],
                )?;
                if is_viewing_contact || current.is_blocked {
                    tx.execute(
                        "UPDATE contacts
                         SET has_unread_reminder = 0,
                             last_read_watermark = CASE
                                 WHEN last_read_watermark IS NULL THEN ?2
                                 ELSE MAX(last_read_watermark, ?2)
                             END
                         WHERE id = ?1;",
                        params![&current.id[..], admitted_seq],
                    )?;
                } else {
                    let mention_inc: i64 = i64::from(message.contains_self_mention);
                    tx.execute(
                        "UPDATE contacts
                         SET unread_count = unread_count + 1,
                             unread_mention_count = unread_mention_count + ?2
                         WHERE id = ?1;",
                        params![&current.id[..], mention_inc],
                    )?;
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
                dto.created_at.clamp(0.0, f64::from(u32::MAX)) as u32
            } else {
                dto.timestamp
            };
            if let Some(dk) = resolve_message_dedup_key_tx(tx, dto, payload_kind, effective_ts)?
                && let Some(existing_id) = query_opt(
                    tx,
                    "SELECT id FROM messages WHERE deduplication_key = ?1 AND radio_id = ?2 LIMIT 1;",
                    params![&dk, &dto.radio_id[..]],
                    |r| Ok(blob_uuid(r, 0)?),
                )?
            {
                return Ok(ChannelMessageSaveOutcome::Duplicate(existing_id));
            }
            let admitted_seq = insert_message_with_transport_tx(tx, dto, transport)?;
            if let Some(channel_id) = dto.channel_id {
                tx.execute(
                    "UPDATE channels
                     SET last_message_date = CASE
                         WHEN last_message_date IS NULL OR last_message_date < ?2 THEN ?2
                         ELSE last_message_date
                     END
                     WHERE id = ?1;",
                    params![&channel_id[..], dto.created_at],
                )?;
                if is_viewing_channel {
                    tx.execute(
                        "UPDATE channels
                         SET has_unread_reminder = 0,
                             last_read_watermark = CASE
                                 WHEN last_read_watermark IS NULL THEN ?2
                                 ELSE MAX(last_read_watermark, ?2)
                             END
                         WHERE id = ?1;",
                        params![&channel_id[..], admitted_seq],
                    )?;
                } else {
                    let mention_inc: i64 = i64::from(dto.contains_self_mention);
                    tx.execute(
                        "UPDATE channels
                         SET unread_count = unread_count + 1,
                             unread_mention_count = unread_mention_count + ?2
                         WHERE id = ?1;",
                        params![&channel_id[..], mention_inc],
                    )?;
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
    let ack_blob: Option<Vec<u8>> = row.get(17)?;
    let ack_codes = ack_blob.as_deref().map(unpack_ack_codes).transpose()?;
    crate::db::row_dto!(row => PendingSendDto {
        id: u 0, radio_id: u 1, target = target, is_resend: g 8, is_single_attempt: g 9,
        message_text: g 10, message_timestamp: g 11, local_node_name: g 12, sequence: g 13,
        enqueued_at: g 14, attempt_count: g 15, next_wire_attempt: g 16,
        ack_codes = ack_codes, ack_sent_at: g 18, ack_deadline: g 19,
    })
}

pub(crate) fn next_sequence_for_radio_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
) -> Result<i64, StorageError> {
    let latest: Option<i64> = tx
        .query_row(
            "SELECT sequence FROM pending_sends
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
            &$d.message_text,
            $d.message_timestamp,
            $d.local_node_name.as_deref(),
            $seq,
            $d.enqueued_at,
            $attempt,
            $d.next_wire_attempt,
            $ack,
            $d.ack_sent_at,
            $d.ack_deadline,
        ]
    };
}

pub(crate) fn insert_pending_send_row_tx(
    tx: &Transaction<'_>,
    dto: &PendingSendDto,
    sequence: i64,
) -> Result<(), StorageError> {
    check_finite(dto.enqueued_at, "enqueued_at")?;
    check_opt_finite(dto.ack_sent_at, "ack_sent_at")?;
    check_opt_finite(dto.ack_deadline, "ack_deadline")?;
    let ack_blob = dto.ack_codes.as_deref().map(pack_ack_codes).transpose()?;
    tx.execute(
        "INSERT INTO pending_sends (id, radio_id, kind, message_id, reaction_id, room_message_id, contact_id, channel_id, is_resend, is_single_attempt, message_text, message_timestamp, local_node_name, sequence, enqueued_at, attempt_count, next_wire_attempt, ack_codes, ack_sent_at, ack_deadline) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20);",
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
        "SELECT EXISTS(SELECT 1 FROM pending_sends WHERE message_id = ?1);",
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

    pub fn stage_pending_send_for_retry(
        &self,
        message_id: UuidBytes,
        refreshed_text: Option<&str>,
        dto: &PendingSendDto,
    ) -> Result<(i64, bool), StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "DELETE FROM pending_sends WHERE message_id = ?1;",
                [&message_id[..]],
            )?;
            let current = query_opt(
                tx,
                "SELECT status, heard_repeats, payload_kind, text FROM messages WHERE id = ?1 LIMIT 1;",
                [&message_id[..]],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, i64>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                    ))
                },
            )?;
            let mut cleared_repeats = false;
            if let Some((status, heard_repeats, payload_kind_raw, existing_text)) = current {
                let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
                let next_text = refreshed_text.unwrap_or(&existing_text);
                let has_inline_media =
                    payload_kind == MessagePayloadKind::Text && has_inline_media_text(next_text);
                let searchable_override =
                    compute_searchable_text_override(payload_kind, next_text);
                let deleted_repeats = tx.execute(
                    "DELETE FROM message_repeats WHERE message_id = ?1;",
                    [&message_id[..]],
                )?;
                cleared_repeats = deleted_repeats > 0 || heard_repeats > 0;
                match status.as_str() {
                    "failed" => {
                        tx.execute(
                            "UPDATE messages SET status = 'pending', retry_attempt = 0, max_retry_attempts = 0, ack_code = NULL, round_trip_time = NULL, failure_seen = 0, heard_repeats = 0, text = ?2, has_inline_media = ?3, searchable_text_override = ?4 WHERE id = ?1;",
                            params![
                                &message_id[..],
                                next_text,
                                has_inline_media,
                                searchable_override.as_deref(),
                            ],
                        )?;
                    }
                    s if s != "delivered" && s != "received" => {
                        tx.execute(
                            "UPDATE messages SET status = 'pending', heard_repeats = 0, text = ?2, has_inline_media = ?3, searchable_text_override = ?4 WHERE id = ?1;",
                            params![
                                &message_id[..],
                                next_text,
                                has_inline_media,
                                searchable_override.as_deref(),
                            ],
                        )?;
                    }
                    _ => {
                        tx.execute(
                            "UPDATE messages SET heard_repeats = 0, text = ?2, has_inline_media = ?3, searchable_text_override = ?4 WHERE id = ?1;",
                            params![
                                &message_id[..],
                                next_text,
                                has_inline_media,
                                searchable_override.as_deref(),
                            ],
                        )?;
                    }
                }
            }
            let seq = insert_pending_send_assigning_sequence_tx(tx, dto)?;
            Ok((seq, cleared_repeats))
        })
    }

    pub fn stage_pending_reaction_send_for_retry(
        &self,
        reaction_id: UuidBytes,
        dto: &PendingSendDto,
    ) -> Result<i64, StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "DELETE FROM pending_sends WHERE reaction_id = ?1;",
                [&reaction_id[..]],
            )?;
            tx.execute(
                "UPDATE reactions SET status_raw_value = ?2, failure_seen = 0 WHERE id = ?1 AND status_raw_value != ?3;",
                params![
                    &reaction_id[..],
                    ReactionStatus::OutgoingPending.as_i64(),
                    ReactionStatus::OutgoingDelivered.as_i64(),
                ],
            )?;
            insert_pending_send_assigning_sequence_tx(tx, dto)
        })
    }

    pub fn stage_pending_room_post_for_retry(
        &self,
        room_message_id: UuidBytes,
        dto: &PendingSendDto,
    ) -> Result<i64, StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "DELETE FROM pending_sends WHERE room_message_id = ?1;",
                [&room_message_id[..]],
            )?;
            tx.execute(
                "UPDATE room_messages
                 SET status = 'pending',
                     retry_attempt = 0,
                     max_retry_attempts = 0,
                     ack_code = NULL,
                     round_trip_time = NULL,
                     failure_seen = 0
                 WHERE id = ?1
                   AND author_kind = 'self_local'
                   AND NOT (status = 'sent' AND ack_code IS NOT NULL);",
                [&room_message_id[..]],
            )?;
            insert_pending_send_assigning_sequence_tx(tx, dto)
        })
    }

    pub fn delete_pending_send(&self, id: UuidBytes) -> Result<(), StorageError> {
        let _ = self.exec_write("DELETE FROM pending_sends WHERE id = ?1;", [&id[..]])?;
        Ok(())
    }

    pub fn has_pending_send(&self, message_id: UuidBytes) -> Result<bool, StorageError> {
        self.with_read(|conn| has_pending_send_tx(conn, message_id))
    }

    pub fn has_pending_reaction_send(&self, reaction_id: UuidBytes) -> Result<bool, StorageError> {
        self.with_read(|conn| {
            query_exists(
                conn,
                "SELECT EXISTS(SELECT 1 FROM pending_sends WHERE reaction_id = ?1);",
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
                "SELECT EXISTS(SELECT 1 FROM pending_sends WHERE room_message_id = ?1);",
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
            "SELECT {PENDING_SEND_COLS} FROM pending_sends WHERE {pred} ORDER BY sequence ASC;"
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
                "SELECT id, radio_id, kind, message_id, reaction_id, room_message_id, contact_id, channel_id, is_resend, is_single_attempt, attempt_count FROM pending_sends WHERE message_id = ?1 AND ack_deadline IS NULL ORDER BY sequence ASC LIMIT 1;",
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
                "UPDATE pending_sends SET attempt_count = ?2 WHERE id = ?1;",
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
                "SELECT id, attempt_count FROM pending_sends WHERE reaction_id = ?1 AND ack_deadline IS NULL ORDER BY sequence ASC LIMIT 1;",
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
                "UPDATE pending_sends SET attempt_count = ?2 WHERE id = ?1;",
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
                "SELECT id, attempt_count FROM pending_sends WHERE room_message_id = ?1 AND ack_deadline IS NULL ORDER BY sequence ASC LIMIT 1;",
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
                "UPDATE pending_sends SET attempt_count = ?2 WHERE id = ?1;",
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
    "id, message_id, received_at, path_nodes, path_length, snr, rssi, rx_log_entry_id";

pub(crate) fn map_message_repeat_row(r: &Row<'_>) -> Result<MessageRepeatDto, StorageError> {
    crate::db::row_dto!(r => MessageRepeatDto {
        id: u 0, message_id: u 1, received_at: g 2, path_nodes: g 3, path_length: g 4,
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

macro_rules! message_repeat_params {
    ($r:expr) => {
        params![
            &$r.id[..],
            &$r.message_id[..],
            $r.received_at,
            &$r.path_nodes,
            $r.path_length,
            $r.snr,
            $r.rssi,
            $r.rx_log_entry_id.as_ref().map(|b| &b[..])
        ]
    };
}
pub(crate) use message_repeat_params;

fn insert_repeat_tx(tx: &Transaction<'_>, dto: &MessageRepeatDto) -> Result<(), StorageError> {
    check_finite(dto.received_at, "received_at")?;
    check_opt_finite(dto.snr, "snr")?;
    tx.execute(
        "INSERT INTO message_repeats (id, message_id, received_at, path_nodes, path_length, snr, rssi, rx_log_entry_id) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8);",
        message_repeat_params!(dto),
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
    received_at: f64,
    path_nodes: &[u8],
    path_length: u8,
    snr: Option<f64>,
    rssi: Option<i64>,
    rx_log_entry_id: Option<UuidBytes>,
) -> Result<i64, StorageError> {
    let repeat_id = new_uuid_v4()?;
    insert_repeat_tx(
        tx,
        &MessageRepeatDto {
            id: repeat_id,
            message_id,
            received_at,
            path_nodes: path_nodes.to_vec(),
            path_length,
            snr,
            rssi,
            rx_log_entry_id,
        },
    )?;
    let next_repeats = heard_repeats.saturating_add(1);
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
            "SELECT {MESSAGE_REPEAT_SELECT_COLS} FROM message_repeats WHERE message_id = ?1 ORDER BY received_at ASC;"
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
        received_at: f64,
        rx_log_entry_id: Option<UuidBytes>,
        canonical_context: Option<&IncomingCanonicalContext>,
    ) -> Result<IncomingPathAdmission, StorageError> {
        check_finite(received_at, "received_at")?;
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
                received_at,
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
        received_at: f64,
        path_nodes: &[u8],
        path_length: u8,
        snr: Option<f64>,
        rssi: Option<i64>,
        rx_log_entry_id: Option<UuidBytes>,
    ) -> Result<Option<i64>, StorageError> {
        check_finite(received_at, "received_at")?;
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
                received_at,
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
        self.with_read_tx(|tx| {
            let (mut contact_ids, mut channel_ids) = (BTreeSet::new(), BTreeSet::new());
            let mut unseen_failed_dm_count = 0i64;
            let mut newest_failed_dm: Option<(f64, i64, UuidBytes)> = None;
            for (cid, ch_id, heard_repeats, created_at) in query_all(
                tx,
                "SELECT contact_id, channel_id, heard_repeats, created_at
                 FROM messages
                 WHERE radio_id = ?1
                   AND status = 'failed'
                   AND direction_raw_value = 1
                   AND failure_seen = 0
                 ORDER BY created_at DESC;",
                [&radio_id[..]],
                |r| {
                    Ok((
                        opt_blob_uuid(r, 0)?,
                        opt_blob_uuid(r, 1)?,
                        r.get::<_, i64>(2)?,
                        r.get::<_, f64>(3)?,
                    ))
                },
            )? {
                if let Some(contact_id) = cid {
                    contact_ids.insert(contact_id);
                    if newest_failed_dm.is_none_or(|(ts, _, _)| created_at > ts) {
                        newest_failed_dm = Some((created_at, heard_repeats, contact_id));
                    }
                    unseen_failed_dm_count += 1;
                }
                channel_ids.extend(ch_id);
            }
            for (contact_id, received_at) in fetch_failed_unseen_dm_reactions_tx(tx, radio_id)? {
                contact_ids.insert(contact_id);
                if newest_failed_dm.is_none_or(|(ts, _, _)| received_at > ts) {
                    newest_failed_dm = Some((received_at, 0, contact_id));
                }
                unseen_failed_dm_count += 1;
            }
            channel_ids.extend(fetch_failed_unseen_channel_reactions_tx(tx, radio_id)?);
            let room_membership_ids = fetch_failed_room_membership_ids_tx(tx, radio_id)?;
            let (newest_failed_dm_repeats_heard, newest_failed_dm_contact_id) =
                match newest_failed_dm {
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
        })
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
