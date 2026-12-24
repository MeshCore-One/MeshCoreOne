use crate::backup::dto::{ContactDto, MessageDto, MessageRepeatDto, ReactionDto};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{
    SqliteStore, blob_prefix_upper_bound, query_all, query_exists, query_opt, sql_placeholders,
};
use crate::error::StorageError;
use crate::store::{
    CHUNK_BIND_LIMIT, PendingSendDto, RecentlyBlockedMessageDto, TextRulesKey, TextRulesKind,
    TextRulesOverride, TextRulesPreference, blob_uuid, check_finite, check_opt_finite,
    clamp_sql_limit,
    contacts::{CONTACT_SELECT_COLS, map_contact_row},
    opt_blob_uuid,
    reactions::{
        ReactionAdmission, admit_reaction_tx, is_hidden_reaction_row, stage_outgoing_reaction_tx,
    },
    text_rules::{
        delete_outgoing_reactions_cascade_tx, fetch_device_node_name_tx, has_recently_blocked_tx,
        parse_opt_override, record_recently_blocked_message_tx,
    },
};
use mc1_codecs::media::MessageTransport;
use mc1_codecs::reactions::{
    ChannelReactionTarget, ParsedReaction, channel_reaction_target_for_transport,
    generate_message_hash, is_reaction_text,
};
use mc1_codecs::{ContactId, content_based_dedup_key};
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params, types::Value};
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::io::{self, ErrorKind};

pub const MESSAGE_DIRECTION_INCOMING: i64 = 0;
pub const MESSAGE_DIRECTION_OUTGOING: i64 = 1;

pub const MESSAGE_STATUS_PENDING: i64 = 0;
pub const MESSAGE_STATUS_SENDING: i64 = 1;
pub const MESSAGE_STATUS_SENT: i64 = 2;
pub const MESSAGE_STATUS_DELIVERED: i64 = 3;
pub const MESSAGE_STATUS_FAILED: i64 = 4;
pub const MESSAGE_STATUS_RETRYING: i64 = 5;

pub(crate) const MESSAGE_COLS: &str = concat!(
    "id, radio_id, contact_id, channel_index, text, timestamp, created_at, sort_date, ",
    "direction_raw_value, status_raw_value, text_type_raw_value, ack_code, path_length, snr, ",
    "rssi, path_nodes, sender_key_prefix, sender_node_name, is_read, reply_to_id, ",
    "round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ",
    "deduplication_key, link_preview_url, link_preview_title, ",
    "contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, ",
    "reaction_summary, reaction_target_message_id, reaction_sender_name, route_type_raw_value, ",
    "region_scope, region_scope_matches_json, transport_raw_value"
);

macro_rules! message_select_cols {
    ($extra:literal, $tail:literal) => {
        concat!(
            "SELECT id, radio_id, contact_id, channel_index, text, timestamp, created_at, sort_date, ",
            "direction_raw_value, status_raw_value, text_type_raw_value, ack_code, path_length, snr, ",
            "rssi, path_nodes, sender_key_prefix, sender_node_name, is_read, reply_to_id, ",
            "round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ",
            "deduplication_key, link_preview_url, link_preview_title, ",
            "contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, ",
            "reaction_summary, reaction_target_message_id, reaction_sender_name, route_type_raw_value, ",
            "region_scope, region_scope_matches_json, transport_raw_value",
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

#[cfg(feature = "apple-swiftdata-migration")]
macro_rules! message_select_no_preview_with_blob_flag {
    ($tail:literal) => {
        $crate::store::messages::message_select_cols!(
            ", EXISTS (SELECT 1 FROM legacy_message_preview_blobs b WHERE b.message_id = messages.id)",
            $tail
        )
    };
}

#[cfg(not(feature = "apple-swiftdata-migration"))]
macro_rules! message_select_no_preview_with_blob_flag {
    ($tail:literal) => {
        $crate::store::messages::message_select_cols!(", 0", $tail)
    };
}

pub(crate) use message_select_cols;
pub(crate) use message_select_no_preview;
pub(crate) use message_select_no_preview_with_blob_flag;

pub(crate) const UPDATE_MESSAGE_REGION_SQL: &str = "UPDATE messages SET region_scope = ?2, region_scope_matches_json = ?3, route_type_raw_value = CASE WHEN direction_raw_value = 0 AND (route_type_raw_value IS NULL OR route_type_raw_value < 0) THEN ?4 ELSE route_type_raw_value END WHERE id = ?1;";

const PENDING_SEND_COLS: &str = "id, radio_id, message_id, kind_raw_value, contact_id, channel_index, is_resend, is_single_attempt, message_text, message_timestamp, local_node_name, sequence, enqueued_at, attempt_count, next_wire_attempt, ack_codes, ack_sent_at, ack_deadline";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MessageStatusUpdate {
    pub updated: bool,
    pub reaction: Option<ReactionAdmission>,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MessageSummaryRow {
    pub message: MessageDto,
    pub has_legacy_preview_blobs: bool,
}

#[cfg(feature = "apple-swiftdata-migration")]
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct LegacyMessagePreviewBlobs {
    pub image_data: Option<Vec<u8>>,
    pub icon_data: Option<Vec<u8>>,
}

pub(crate) fn map_message_summary_row(row: &Row<'_>) -> Result<MessageSummaryRow, StorageError> {
    let message = map_message_row(row)?;
    let has_legacy_preview_blobs: bool = row.get(40)?;
    Ok(MessageSummaryRow {
        message,
        has_legacy_preview_blobs,
    })
}

pub(crate) fn map_message_row(row: &Row<'_>) -> Result<MessageDto, StorageError> {
    let raw_route: Option<i64> = row.get(36)?;
    let route_type = raw_route
        .and_then(|v| u8::try_from(v).ok())
        .filter(|v| *v <= 3);
    let matches_json: String = row.get(38)?;
    let region_scope_matches: Vec<String> = serde_json::from_str(&matches_json)?;
    let transport_raw_value = Some(MessageTransport::from_i64(row.get(39)?).as_i64() as u8);
    crate::db::row_dto!(row => MessageDto {
        id: u 0, radio_id: u 1, contact_id: ou 2, channel_index: g 3, text: g 4,
        timestamp: g 5, created_at: g 6, sort_date: g 7, direction: g 8, status: g 9,
        text_type: g 10, ack_code: g 11, path_length: g 12, snr: g 13, rssi: g 14,
        path_nodes: g 15, sender_key_prefix: g 16, sender_node_name: g 17, is_read: g 18,
        reply_to_id: ou 19, round_trip_time: g 20, heard_repeats: g 21, send_count: g 22,
        retry_attempt: g 23, max_retry_attempts: g 24, deduplication_key: g 25,
        link_preview_url: g 26, link_preview_title: g 27, link_preview_image_data = None,
        link_preview_icon_data = None, link_preview_fetched = false, contains_self_mention: g 28,
        mention_seen: g 29, failure_seen: g 30, timestamp_corrected: g 31, sender_timestamp: g 32,
        reaction_summary: g 33, reaction_target_message_id: ou 34, reaction_sender_name: g 35,
        route_type = route_type, region_scope: g 37, region_scope_matches = region_scope_matches,
        transport_raw_value = transport_raw_value,
    })
}

pub(crate) fn map_message_row_with_transport(
    row: &Row<'_>,
) -> Result<(MessageDto, MessageTransport), StorageError> {
    let message = map_message_row(row)?;
    let transport = MessageTransport::from_i64(i64::from(message.transport_raw_value.unwrap_or(0)));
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

pub(crate) fn infer_message_dto_transport(dto: &MessageDto) -> MessageTransport {
    MessageTransport::infer(
        dto.channel_index,
        dto.direction == MESSAGE_DIRECTION_OUTGOING,
        &dto.text,
        dto.sender_timestamp,
        dto.sender_node_name.as_deref(),
        dto.deduplication_key.as_deref(),
    )
}

macro_rules! message_params {
    ($m:expr, $ts:expr, $sort:expr, $dk:expr, $route:expr, $matches:expr, $transport:expr) => {
        params![
            &$m.id[..],
            &$m.radio_id[..],
            $m.contact_id.as_ref().map(|b| &b[..]),
            $m.channel_index,
            &$m.text,
            $ts,
            $m.created_at,
            $sort,
            $m.direction,
            $m.status,
            $m.text_type,
            $m.ack_code,
            $m.path_length,
            $m.snr,
            $m.rssi,
            $m.path_nodes.as_deref(),
            $m.sender_key_prefix.as_deref(),
            $m.sender_node_name.as_deref(),
            $m.is_read,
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
            $m.reaction_target_message_id.as_ref().map(|b| &b[..]),
            $m.reaction_sender_name.as_deref(),
            $route,
            $m.region_scope.as_deref(),
            $matches,
            $transport
        ]
    };
}
pub(crate) use message_params;

pub(crate) fn resolve_message_dto_transport(dto: &MessageDto) -> MessageTransport {
    match dto.transport_raw_value {
        Some(raw) => MessageTransport::from_i64(i64::from(raw)),
        None => infer_message_dto_transport(dto),
    }
}

pub(crate) fn insert_message_tx(
    tx: &Transaction<'_>,
    dto: &MessageDto,
) -> Result<(), StorageError> {
    insert_message_with_transport_tx(tx, dto, resolve_message_dto_transport(dto))
}

pub(crate) fn insert_message_with_transport_tx(
    tx: &Transaction<'_>,
    dto: &MessageDto,
    transport: MessageTransport,
) -> Result<(), StorageError> {
    check_finite(dto.created_at, "created_at")?;
    check_finite(dto.sort_date, "sort_date")?;
    check_opt_finite(dto.snr, "snr")?;
    let effective_ts = if dto.timestamp == 0 {
        dto.created_at.clamp(0.0, f64::from(u32::MAX)) as u32
    } else {
        dto.timestamp
    };
    let matches_json = serde_json::to_string(&dto.region_scope_matches)?;
    tx.execute(
        "INSERT INTO messages (id, radio_id, contact_id, channel_index, text, timestamp, created_at, sort_date, direction_raw_value, status_raw_value, text_type_raw_value, ack_code, path_length, snr, rssi, path_nodes, sender_key_prefix, sender_node_name, is_read, reply_to_id, round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key, link_preview_url, link_preview_title, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary, reaction_target_message_id, reaction_sender_name, route_type_raw_value, region_scope, region_scope_matches_json, transport_raw_value) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40);",
        message_params!(dto, effective_ts, dto.sort_date, dto.deduplication_key.as_deref(), dto.route_type.map(i64::from), &matches_json, transport.as_i64()),
    )?;
    Ok(())
}

fn query_messages_page(
    conn: &Connection,
    sql: &str,
    params: impl rusqlite::Params,
) -> Result<Vec<MessageDto>, StorageError> {
    let mut out = query_all(conn, sql, params, map_message_row)?;
    out.reverse();
    Ok(out)
}

fn query_messages_for_contact(
    conn: &Connection,
    contact_id: UuidBytes,
    limit: usize,
    offset: usize,
) -> Result<Vec<MessageDto>, StorageError> {
    query_messages_page(
        conn,
        message_select_no_preview!(
            "WHERE contact_id = ?1 AND +channel_index IS NULL AND EXISTS (SELECT 1 FROM contacts c WHERE c.id = ?1 AND c.radio_id = messages.radio_id) ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?2 OFFSET ?3;"
        ),
        params![
            &contact_id[..],
            clamp_sql_limit(limit),
            clamp_sql_limit(offset)
        ],
    )
}

fn query_messages_for_contact_in_radio(
    conn: &Connection,
    radio_id: UuidBytes,
    contact_id: UuidBytes,
    limit: usize,
    offset: usize,
) -> Result<Vec<MessageDto>, StorageError> {
    query_messages_page(
        conn,
        message_select_no_preview!(
            "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_index IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3 OFFSET ?4;"
        ),
        params![
            &contact_id[..],
            &radio_id[..],
            clamp_sql_limit(limit),
            clamp_sql_limit(offset)
        ],
    )
}

fn query_messages_for_channel(
    conn: &Connection,
    radio_id: UuidBytes,
    channel_index: u8,
    limit: usize,
    offset: usize,
) -> Result<Vec<MessageDto>, StorageError> {
    query_messages_page(
        conn,
        message_select_no_preview!(
            "WHERE radio_id = ?1 AND channel_index = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3 OFFSET ?4;"
        ),
        params![
            &radio_id[..],
            channel_index,
            clamp_sql_limit(limit),
            clamp_sql_limit(offset)
        ],
    )
}

impl SqliteStore {
    pub fn save_message(&self, dto: &MessageDto) -> Result<(), StorageError> {
        self.with_write_tx(|tx| insert_message_tx(tx, dto))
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

    pub fn fetch_message_summary_by_id(
        &self,
        id: UuidBytes,
    ) -> Result<Option<MessageSummaryRow>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                message_select_no_preview_with_blob_flag!(
                    "WHERE id = ?1 AND NOT EXISTS (SELECT 1 FROM pending_radio_erases p WHERE p.radio_id = messages.radio_id) LIMIT 1;"
                ),
                [&id[..]],
                map_message_summary_row,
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

    pub fn fetch_messages_for_contact(
        &self,
        contact_id: UuidBytes,
        limit: usize,
        offset: usize,
    ) -> Result<Vec<MessageDto>, StorageError> {
        self.with_read(|conn| query_messages_for_contact(conn, contact_id, limit, offset))
    }

    pub fn fetch_messages_for_channel(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
        limit: usize,
        offset: usize,
    ) -> Result<Vec<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_messages_for_channel(conn, radio_id, channel_index, limit, offset)
        })
    }

    pub fn fetch_last_messages(
        &self,
        radio_id: UuidBytes,
        contact_ids: &[UuidBytes],
        limit: usize,
    ) -> Result<BTreeMap<UuidBytes, Vec<MessageDto>>, StorageError> {
        self.with_read_tx(|tx| {
            contact_ids
                .iter()
                .map(|&cid| {
                    Ok((
                        cid,
                        query_messages_for_contact_in_radio(tx, radio_id, cid, limit, 0)?,
                    ))
                })
                .collect()
        })
    }

    pub fn save_message_with_transport(
        &self,
        dto: &MessageDto,
        transport: MessageTransport,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| insert_message_with_transport_tx(tx, dto, transport))
    }

    pub fn fetch_message_transport(
        &self,
        id: UuidBytes,
    ) -> Result<Option<MessageTransport>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                "SELECT transport_raw_value FROM messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| Ok(MessageTransport::from_i64(r.get(0)?)),
            )
        })
    }

    #[cfg(feature = "apple-swiftdata-migration")]
    pub fn fetch_legacy_message_preview_blobs(
        &self,
        radio_id: UuidBytes,
        message_id: UuidBytes,
    ) -> Result<Option<LegacyMessagePreviewBlobs>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                "SELECT image_data, icon_data FROM legacy_message_preview_blobs WHERE message_id = ?1 AND radio_id = ?2 LIMIT 1;",
                params![&message_id[..], &radio_id[..]],
                |r| crate::db::row_dto!(r => LegacyMessagePreviewBlobs { image_data: g 0, icon_data: g 1 }),
            )
        })
    }

    pub fn fetch_last_messages_for_radio_no_preview(
        &self,
        radio_id: UuidBytes,
        contact_ids: &[UuidBytes],
        limit: usize,
    ) -> Result<BTreeMap<UuidBytes, Vec<MessageSummaryRow>>, StorageError> {
        let lim = clamp_sql_limit(limit);
        let sql = message_select_no_preview_with_blob_flag!(
            "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_index IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
        );
        self.with_read_tx(|tx| {
            query_last_summaries(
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

    pub fn fetch_last_channel_messages_no_preview(
        &self,
        channels: &[(UuidBytes, u8, UuidBytes)],
        limit: usize,
    ) -> Result<BTreeMap<UuidBytes, Vec<MessageSummaryRow>>, StorageError> {
        let lim = clamp_sql_limit(limit);
        let sql = message_select_no_preview_with_blob_flag!(
            "WHERE radio_id = ?1 AND channel_index = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
        );
        self.with_read_tx(|tx| {
            query_last_summaries(
                tx,
                sql,
                channels.iter().map(|&(rid, ch, cid)| {
                    (
                        cid,
                        [
                            Value::Blob(rid.to_vec()),
                            Value::Integer(i64::from(ch)),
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
        channel_index: u8,
        limit: usize,
    ) -> Result<Vec<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                message_select_no_preview!(
                    "WHERE radio_id = ?1 AND channel_index = ?2 AND reaction_target_message_id IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
                ),
                params![&radio_id[..], channel_index, clamp_sql_limit(limit)],
                map_message_row,
            )
        })
    }

    pub fn find_channel_message_for_reaction(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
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
                    "WHERE radio_id = ?1 AND channel_index = ?2 AND reaction_target_message_id IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
                ),
                params![&radio_id[..], channel_index, clamp_sql_limit(limit)],
                map_message_row_with_transport,
            )
        })?;
        Ok(candidates.into_iter().find_map(|(c, transport)| {
            let target = channel_reaction_target_for_transport(
                transport,
                c.channel_index,
                c.direction == MESSAGE_DIRECTION_OUTGOING,
                &c.text,
                c.timestamp,
                c.sender_timestamp,
                c.sender_node_name.as_deref(),
                local_node_name,
            );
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
                message_select_no_preview!("WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_index IS NULL AND reaction_target_message_id IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"),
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

fn query_last_summaries<K: Ord>(
    tx: &rusqlite::Connection,
    sql: &str,
    items: impl IntoIterator<Item = (K, [Value; 3])>,
) -> Result<BTreeMap<K, Vec<MessageSummaryRow>>, StorageError> {
    let mut stmt = tx.prepare(sql)?;
    let mut out = BTreeMap::new();
    for (key, vals) in items {
        let mut rows = stmt.query(rusqlite::params_from_iter(vals))?;
        let mut msgs = Vec::new();
        while let Some(r) = rows.next()? {
            msgs.push(map_message_summary_row(r)?);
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
        tx.execute(
            &format!("UPDATE messages SET mention_seen = 1 WHERE {where_sql};"),
            p,
        )?;
    }
    Ok(ids)
}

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
            mark_mentions_seen_tx(
                tx,
                "contact_id = ?1 AND channel_index IS NULL AND contains_self_mention != 0 AND mention_seen = 0",
                [&contact_id[..]],
            )
        })
    }

    pub fn mark_channel_mentions_seen_returning_ids(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
    ) -> Result<Vec<UuidBytes>, StorageError> {
        self.with_write_tx(|tx| {
            mark_mentions_seen_tx(
                tx,
                "radio_id = ?1 AND channel_index = ?2 AND contains_self_mention != 0 AND mention_seen = 0",
                params![&radio_id[..], channel_index],
            )
        })
    }

    pub fn mark_message_as_read(&self, id: UuidBytes) -> Result<(), StorageError> {
        let _ = self.exec_write("UPDATE messages SET is_read = 1 WHERE id = ?1;", [&id[..]])?;
        Ok(())
    }

    pub fn update_message_status_unless_delivered(
        &self,
        id: UuidBytes,
        status: i64,
    ) -> Result<bool, StorageError> {
        Ok(self
            .update_message_status_unless_delivered_with_reaction(id, status)?
            .updated)
    }

    pub fn update_message_status_unless_delivered_with_reaction(
        &self,
        id: UuidBytes,
        status: i64,
    ) -> Result<MessageStatusUpdate, StorageError> {
        self.with_write_tx(|tx| {
            let Some(prev_status) = query_msg_status_tx(tx, id)? else {
                return Ok(MessageStatusUpdate {
                    updated: false,
                    reaction: None,
                });
            };
            if prev_status == MESSAGE_STATUS_DELIVERED {
                return Ok(MessageStatusUpdate {
                    updated: false,
                    reaction: None,
                });
            }
            let fail_clause =
                if status == MESSAGE_STATUS_FAILED && prev_status != MESSAGE_STATUS_FAILED {
                    ", failure_seen = 0"
                } else {
                    ""
                };
            tx.execute(
                &format!("UPDATE messages SET status_raw_value = ?2{fail_clause} WHERE id = ?1;"),
                params![&id[..], status],
            )?;
            let reaction = stage_outgoing_reaction_tx(tx, id)?;
            Ok(MessageStatusUpdate {
                updated: true,
                reaction,
            })
        })
    }

    pub fn update_message_retry_status(
        &self,
        id: UuidBytes,
        status: i64,
        retry_attempt: i64,
        max_retry_attempts: i64,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE messages SET status_raw_value = ?2, retry_attempt = ?3, max_retry_attempts = ?4 WHERE id = ?1 AND status_raw_value NOT IN (?5, ?6);",
            params![&id[..], status, retry_attempt, max_retry_attempts, MESSAGE_STATUS_DELIVERED, MESSAGE_STATUS_FAILED],
        )?;
        Ok(())
    }

    pub fn update_message_text(&self, id: UuidBytes, text: &str) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE messages SET text = ?2 WHERE id = ?1;",
            params![&id[..], text],
        )?;
        Ok(())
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

    pub fn commit_outgoing_direct_message_timestamp(
        &self,
        id: UuidBytes,
        timestamp: u32,
    ) -> Result<bool, StorageError> {
        self.with_write_tx(|tx| {
            let Some(status) = query_msg_status_tx(tx, id)? else {
                return Ok(false);
            };
            if status == MESSAGE_STATUS_DELIVERED {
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
        status: i64,
        round_trip_time: Option<u32>,
    ) -> Result<Option<ReactionAdmission>, StorageError> {
        self.with_write_tx(|tx| {
            let Some(prev_status) = query_msg_status_tx(tx, id)? else {
                return Ok(None);
            };
            if (prev_status == MESSAGE_STATUS_DELIVERED || prev_status == MESSAGE_STATUS_FAILED)
                && status != prev_status
            {
                return Ok(None);
            }
            tx.execute(
                "UPDATE messages SET ack_code = ?2, status_raw_value = ?3, round_trip_time = ?4 WHERE id = ?1;",
                params![&id[..], ack_code, status, round_trip_time],
            )?;
            stage_outgoing_reaction_tx(tx, id)
        })
    }

    pub fn update_message_region(
        &self,
        id: UuidBytes,
        region_scope: Option<&str>,
        region_scope_matches: &[String],
    ) -> Result<(), StorageError> {
        let matches_json = serde_json::to_string(region_scope_matches)?;
        let _ = self.exec_write(
            UPDATE_MESSAGE_REGION_SQL,
            params![
                &id[..],
                region_scope,
                &matches_json,
                i64::from(meshcore::RouteType::TcFlood.as_byte())
            ],
        )?;
        Ok(())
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
    is_dm: bool,
) -> Result<Option<f64>, StorageError> {
    let mut stmt = tx.prepare(sql)?;
    let mut rows = stmt.query(params)?;
    while let Some(r) = rows.next()? {
        let sort_date: f64 = r.get(0)?;
        let text: String = r.get(1)?;
        let dir: i64 = r.get(2)?;
        let status: i64 = r.get(3)?;
        let has_target = opt_blob_uuid(r, 4)?.is_some();
        if !is_hidden_reaction_row(has_target, &text, dir, status, is_dm) {
            return Ok(Some(sort_date));
        }
    }
    Ok(None)
}

impl SqliteStore {
    pub fn delete_message_with_parent_recompute(
        &self,
        id: UuidBytes,
    ) -> Result<(usize, bool, bool), StorageError> {
        self.with_write_tx(|tx| {
            let parent = query_opt(
                tx,
                "SELECT radio_id, contact_id, channel_index FROM messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| Ok((blob_uuid(r, 0)?, opt_blob_uuid(r, 1)?, r.get::<_, Option<u8>>(2)?)),
            )?;
            let mut deleted_count = delete_outgoing_reactions_cascade_tx(tx, &[id])?;
            let (mut touched_contact, mut touched_channel) = (false, false);
            if let Some((radio_id, contact_id, channel_index)) = parent {
                deleted_count += tx.execute("DELETE FROM messages WHERE id = ?1;", [&id[..]])?;
                if let Some(cid) = contact_id {
                    let newest = newest_visible_sort_date_tx(
                        tx,
                        "SELECT sort_date, text, direction_raw_value, status_raw_value, reaction_target_message_id FROM messages WHERE contact_id = ?1 AND channel_index IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC;",
                        [&cid[..]],
                        true,
                    )?;
                    tx.execute("UPDATE contacts SET last_message_date = ?2 WHERE id = ?1;", params![&cid[..], newest])?;
                    touched_contact = true;
                }
                if let Some(ch_idx) = channel_index {
                    let newest = newest_visible_sort_date_tx(
                        tx,
                        "SELECT sort_date, text, direction_raw_value, status_raw_value, reaction_target_message_id FROM messages WHERE radio_id = ?1 AND channel_index = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC;",
                        params![&radio_id[..], ch_idx],
                        false,
                    )?;
                    tx.execute("UPDATE channels SET last_message_date = ?3 WHERE radio_id = ?1 AND channel_index = ?2;", params![&radio_id[..], ch_idx, newest])?;
                    touched_channel = true;
                }
            }
            Ok((deleted_count, touched_contact, touched_channel))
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
                message_select_no_preview!("WHERE contact_id = ?1 AND +channel_index IS NULL AND direction_raw_value = ?2 AND is_read = 0 AND EXISTS (SELECT 1 FROM contacts c WHERE c.id = ?1 AND c.radio_id = messages.radio_id) ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT 1;"),
                params![&contact_id[..], MESSAGE_DIRECTION_INCOMING],
                map_message_row,
            )
        })
    }

    pub fn find_sent_channel_message(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
        timestamp: u32,
        text: &str,
    ) -> Result<Option<MessageDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                message_select_no_preview!("WHERE radio_id = ?1 AND channel_index = ?2 AND timestamp = ?3 AND direction_raw_value = ?4 AND text = ?5 ORDER BY created_at DESC LIMIT 1;"),
                params![&radio_id[..], channel_index, timestamp, MESSAGE_DIRECTION_OUTGOING, text],
                map_message_row,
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
) -> Result<Option<(ContactDto, TextRulesOverride)>, StorageError> {
    if captured_contact.radio_id != radio_id {
        return Ok(None);
    }
    let sql = format!(
        "SELECT {CONTACT_SELECT_COLS}, text_rules_override FROM contacts WHERE id = ?1 LIMIT 1;"
    );
    let Some((dto, raw_override)) = query_opt(tx, &sql, [&captured_contact.id[..]], |r| {
        Ok((map_contact_row(r)?, r.get::<_, Option<String>>(24)?))
    })?
    else {
        return Ok(None);
    };
    if dto.radio_id != radio_id {
        return Ok(None);
    }
    Ok(Some((dto, parse_opt_override(raw_override))))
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
    if prefix.len() != DM_SENDER_PREFIX_LEN {
        return Ok(None);
    }
    let body = incoming.text.as_bytes();

    if let Some(key) = incoming.deduplication_key.as_deref()
        && let Some(saved) = query_opt(
            tx,
            message_select_no_preview!("WHERE deduplication_key = ?1 AND radio_id = ?2 LIMIT 1;"),
            params![key, &incoming.radio_id[..]],
            map_message_row,
        )?
    {
        let saved_wire_ts = saved
            .sender_timestamp
            .or_else(|| (!saved.timestamp_corrected).then_some(saved.timestamp));
        if saved.direction == MESSAGE_DIRECTION_INCOMING
            && saved.channel_index.is_none()
            && saved.sender_key_prefix.as_deref() == Some(prefix)
            && saved.text_type == incoming.text_type
            && saved_wire_ts == Some(wire_timestamp)
            && saved.text.as_bytes() == body
        {
            return Ok(Some(saved));
        }
    }

    for sql in [
        message_select_no_preview!(
            "WHERE radio_id = ?1 AND sender_key_prefix = ?2 AND sender_timestamp = ?3 AND direction_raw_value = ?4 AND channel_index IS NULL AND text_type_raw_value = ?5 AND text = ?6 LIMIT 1;"
        ),
        message_select_no_preview!(
            "WHERE radio_id = ?1 AND sender_key_prefix = ?2 AND timestamp = ?3 AND sender_timestamp IS NULL AND timestamp_corrected = 0 AND direction_raw_value = ?4 AND channel_index IS NULL AND text_type_raw_value = ?5 AND text = ?6 LIMIT 1;"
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
                "SELECT id, text, timestamp, sender_timestamp, sort_date, sender_key_prefix, sender_node_name, is_read, contains_self_mention, mention_seen FROM messages WHERE radio_id = ?1 AND contact_id IS NULL AND channel_index IS NULL AND direction_raw_value = ?2;",
                params![&radio_id[..], MESSAGE_DIRECTION_INCOMING],
                |r| {
                    Ok((
                        blob_uuid(r, 0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, u32>(2)?,
                        r.get::<_, Option<u32>>(3)?,
                        r.get::<_, f64>(4)?,
                        r.get::<_, Option<Vec<u8>>>(5)?,
                        r.get::<_, Option<String>>(6)?,
                        r.get::<_, bool>(7)?,
                        r.get::<_, bool>(8)?,
                        r.get::<_, bool>(9)?,
                    ))
                },
            )?;
            if orphans.is_empty() {
                return Ok(BTreeMap::new());
            }

            let mut existing_contacts: BTreeMap<UuidBytes, (bool, Option<f64>)> = BTreeMap::new();
            for chunk in contacts.chunks(CHUNK_BIND_LIMIT.saturating_sub(1)) {
                let sql = format!(
                    "SELECT id, is_blocked, last_message_date FROM contacts WHERE radio_id = ?1 AND id IN ({});",
                    sql_placeholders(chunk.len(), 2)
                );
                let mut vals = Vec::with_capacity(1 + chunk.len());
                vals.push(Value::Blob(radio_id.to_vec()));
                vals.extend(chunk.iter().map(|(cid, _)| Value::Blob(cid.to_vec())));
                for (cid, is_blocked, last_date) in query_all(
                    tx,
                    &sql,
                    rusqlite::params_from_iter(vals),
                    |r| Ok((blob_uuid(r, 0)?, r.get::<_, bool>(1)?, r.get::<_, Option<f64>>(2)?)),
                )? {
                    existing_contacts.insert(cid, (is_blocked, last_date));
                }
            }
            if existing_contacts.is_empty() {
                return Ok(BTreeMap::new());
            }

            let prefix_lens: BTreeSet<usize> = orphans
                .iter()
                .filter_map(|o| o.5.as_deref().filter(|p| !p.is_empty()).map(<[u8]>::len))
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
            let mut upd_msg = tx.prepare("UPDATE messages SET contact_id = ?2, deduplication_key = ?3 WHERE id = ?1;")?;
            let mut del_dup = tx.prepare("DELETE FROM messages WHERE id = ?1;")?;
            let mut has_dup = tx.prepare("SELECT EXISTS(SELECT 1 FROM messages WHERE radio_id = ?1 AND deduplication_key = ?2 AND id != ?3);")?;
            let mut seen_dedups = HashSet::new();
            for (msg_id, text, ts, sender_ts, sort_date, prefix_opt, sender_name, is_read, has_mention, mention_seen) in orphans {
                let Some(prefix) = prefix_opt.as_deref().filter(|p| !p.is_empty()) else { continue };
                let Some(Some(cid)) = by_prefix.get(&prefix.len()).and_then(|m| m.get(prefix)).copied() else { continue };
                if !existing_contacts.contains_key(&cid) { continue }
                let dedup = content_based_dedup_key(
                    Some(&ContactId(cid)),
                    None,
                    sender_name.as_deref(),
                    sender_ts.unwrap_or(ts),
                    &text,
                );
                let already_present = !seen_dedups.insert(dedup.clone())
                    || has_dup.query_row(params![&radio_id[..], &dedup, &msg_id[..]], |r| r.get::<_, bool>(0))?;
                if already_present {
                    del_dup.execute([&msg_id[..]])?;
                    continue;
                }
                upd_msg.execute(params![&msg_id[..], &cid[..], &dedup])?;
                *adopted.entry(cid).or_insert(0) += 1;
                if !is_reaction_text(&text, true) {
                    newest_date.entry(cid).and_modify(|c| *c = c.max(sort_date)).or_insert(sort_date);
                    if !is_read { *unread_adds.entry(cid).or_insert(0) += 1; }
                    if has_mention && !mention_seen { *mention_adds.entry(cid).or_insert(0) += 1; }
                }
            }
            drop(upd_msg);
            drop(del_dup);
            drop(has_dup);

            let mut upd_date = tx.prepare("UPDATE contacts SET last_message_date = ?2 WHERE id = ?1;")?;
            let mut upd_counts = tx.prepare("UPDATE contacts SET unread_count = unread_count + ?2, unread_mention_count = unread_mention_count + ?3 WHERE id = ?1;")?;
            for &cid in adopted.keys() {
                let &(is_blocked, prev_date) = &existing_contacts[&cid];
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
    ) -> Result<(DirectMessageAdmission, bool), StorageError> {
        check_finite(message.created_at, "created_at")?;
        self.with_write_tx(|tx| {
            let contact_and_override = if let Some(captured) = captured_contact {
                let Some(pair) = fetch_current_dm_contact_tx(tx, captured, message.radio_id)?
                else {
                    return Ok((DirectMessageAdmission::Discarded, false));
                };
                Some(pair)
            } else {
                None
            };

            let wire_timestamp = message.sender_timestamp.unwrap_or(message.timestamp);
            if let Some(saved) = saved_direct_message_tx(tx, message, wire_timestamp)? {
                return Ok((DirectMessageAdmission::Replay(Box::new(saved)), false));
            }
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

            let (contact, contact_override) = match contact_and_override {
                Some((c, ovr)) => (Some(c), ovr),
                None => (None, TextRulesOverride::Inherit),
            };
            let is_reaction = contact.is_some() && is_reaction_text(&message.text, true);
            if let Some(pref) = preference
                && !pref.rules().is_empty()
                && contact.as_ref().is_none_or(|c| !c.is_blocked)
            {
                let key = contact.as_ref().map(|c| TextRulesKey {
                    radio_id: message.radio_id,
                    conversation_id: c.id,
                });
                if pref.effective(TextRulesKind::DirectMessage, key, contact_override) {
                    let unique_sender = match message.sender_key_prefix.as_deref() {
                        Some(prefix) => unique_dm_sender_tx(tx, message.radio_id, prefix)?,
                        None => None,
                    };
                    let sender_name = unique_sender.as_ref().map(|(_, n)| n.as_str());
                    let body_for_match = (!is_reaction).then_some(message.text.as_str());
                    if let Some(rule_match) = pref.first_match(body_for_match, sender_name) {
                        let recorded = if !is_reaction {
                            let conv_name = contact.as_ref().map(|c| {
                                c.nickname
                                    .as_deref()
                                    .map(str::trim)
                                    .filter(|s| !s.is_empty())
                                    .unwrap_or(&c.name)
                                    .to_owned()
                            });
                            let entry = RecentlyBlockedMessageDto {
                                id: new_uuid_v4()?,
                                radio_id: message.radio_id,
                                conversation_id: None,
                                sender_prefix: message.sender_key_prefix.clone(),
                                sender_timestamp: wire_timestamp,
                                text_type_raw_value: Some(wire_text_type),
                                wire_text: message.text.as_bytes().to_vec(),
                                arrived_at: message.created_at,
                                body: message.text.clone(),
                                sender: unique_sender.as_ref().map(|(_, n)| n.clone()),
                                conversation_name: conv_name,
                                radio_name: fetch_device_node_name_tx(tx, &message.radio_id)?,
                                rule_match: Some(rule_match),
                                contact_id: unique_sender.map(|(id, _)| id),
                            };
                            record_recently_blocked_message_tx(tx, &entry)?
                        } else {
                            false
                        };
                        return Ok((DirectMessageAdmission::Discarded, recorded));
                    }
                }
            }

            if let Some(current) = contact {
                if is_reaction {
                    return Ok((DirectMessageAdmission::Reaction(Box::new(current)), false));
                }
                insert_message_tx(tx, message)?;
                return Ok((
                    DirectMessageAdmission::Saved(Some(Box::new(current))),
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
    ) -> Result<ChannelMessageSaveOutcome, StorageError> {
        self.with_write_tx(|tx| {
            if let Some(dk) = dto.deduplication_key.as_deref()
                && let Some(existing_id) = query_opt(
                    tx,
                    "SELECT id FROM messages WHERE deduplication_key = ?1 AND radio_id = ?2 LIMIT 1;",
                    params![dk, &dto.radio_id[..]],
                    |r| Ok(blob_uuid(r, 0)?),
                )?
            {
                return Ok(ChannelMessageSaveOutcome::Duplicate(existing_id));
            }
            insert_message_tx(tx, dto)?;
            Ok(ChannelMessageSaveOutcome::Saved)
        })
    }

    pub fn update_contact_after_direct_message(
        &self,
        message: &MessageDto,
        contact: &ContactDto,
        is_viewing_contact: bool,
    ) -> Result<Option<ContactDto>, StorageError> {
        check_finite(message.created_at, "created_at")?;
        self.with_write_tx(|tx| {
            let Some((current, _)) = fetch_current_dm_contact_tx(tx, contact, message.radio_id)?
            else {
                return Ok(None);
            };
            tx.execute(
                "UPDATE contacts SET last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?2 THEN ?2 ELSE last_message_date END WHERE id = ?1;",
                params![&current.id[..], message.created_at],
            )?;
            if !is_viewing_contact && !current.is_blocked {
                let mention_inc: i64 = i64::from(message.contains_self_mention);
                tx.execute(
                    "UPDATE contacts
                     SET unread_count = unread_count + 1,
                         unread_mention_count = unread_mention_count + ?2
                     WHERE id = ?1;",
                    params![&current.id[..], mention_inc],
                )?;
            }
            Ok(Some(current))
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

pub const PENDING_SEND_KIND_DM: i64 = 0;
pub const PENDING_SEND_KIND_CHANNEL: i64 = 1;
pub const INITIAL_ATTEMPT_COUNT: i64 = 0;

fn is_valid_pending_send_kind(kind: i64) -> bool {
    kind == PENDING_SEND_KIND_DM || kind == PENDING_SEND_KIND_CHANNEL
}

pub(crate) fn map_pending_send_row(row: &Row<'_>) -> Result<PendingSendDto, StorageError> {
    let ack_blob: Option<Vec<u8>> = row.get(15)?;
    let ack_codes = ack_blob.as_deref().map(unpack_ack_codes).transpose()?;
    crate::db::row_dto!(row => PendingSendDto {
        id: u 0, radio_id: u 1, message_id: u 2, kind_raw_value: g 3, contact_id: ou 4,
        channel_index: g 5, is_resend: g 6, is_single_attempt: g 7, message_text: g 8,
        message_timestamp: g 9, local_node_name: g 10, sequence: g 11, enqueued_at: g 12,
        attempt_count: g 13, next_wire_attempt: g 14, ack_codes = ack_codes,
        ack_sent_at: g 16, ack_deadline: g 17,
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
            &$d.message_id[..],
            $d.kind_raw_value,
            $d.contact_id.as_ref().map(|b| &b[..]),
            $d.channel_index,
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
#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) use pending_send_params;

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
        "INSERT INTO pending_sends (id, radio_id, message_id, kind_raw_value, contact_id, channel_index, is_resend, is_single_attempt, message_text, message_timestamp, local_node_name, sequence, enqueued_at, attempt_count, next_wire_attempt, ack_codes, ack_sent_at, ack_deadline) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18);",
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
    ) -> Result<i64, StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "DELETE FROM pending_sends WHERE message_id = ?1;",
                [&message_id[..]],
            )?;
            let current = query_opt(tx, "SELECT status_raw_value FROM messages WHERE id = ?1 LIMIT 1;", [&message_id[..]], |r| Ok(r.get::<_, i64>(0)?))?;
            match current {
                Some(MESSAGE_STATUS_FAILED) => {
                    tx.execute("UPDATE messages SET status_raw_value = ?2, retry_attempt = 0, max_retry_attempts = 0, ack_code = NULL, round_trip_time = NULL, failure_seen = 0, text = COALESCE(?3, text) WHERE id = ?1;", params![&message_id[..], MESSAGE_STATUS_PENDING, refreshed_text])?;
                }
                Some(status) if status != MESSAGE_STATUS_DELIVERED => {
                    tx.execute("UPDATE messages SET status_raw_value = ?2, text = COALESCE(?3, text) WHERE id = ?1;", params![&message_id[..], MESSAGE_STATUS_PENDING, refreshed_text])?;
                }
                Some(_) => {
                    if let Some(new_text) = refreshed_text {
                        tx.execute("UPDATE messages SET text = ?2 WHERE id = ?1;", params![&message_id[..], new_text])?;
                    }
                }
                None => {}
            }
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

    pub fn fetch_pending_sends(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<PendingSendDto>, StorageError> {
        self.fetch_pending_sends_where("radio_id = ?1", radio_id, true)
    }

    pub fn fetch_pending_sends_for_message(
        &self,
        message_id: UuidBytes,
    ) -> Result<Vec<PendingSendDto>, StorageError> {
        self.fetch_pending_sends_where("message_id = ?1", message_id, false)
    }

    fn fetch_pending_sends_where(
        &self,
        pred: &str,
        id: UuidBytes,
        warn_unknown: bool,
    ) -> Result<Vec<PendingSendDto>, StorageError> {
        let sql = format!(
            "SELECT {PENDING_SEND_COLS} FROM pending_sends WHERE {pred} ORDER BY sequence ASC;"
        );
        self.with_read(|conn| {
            let rows = query_all(conn, &sql, [&id[..]], |r| {
                let kind: i64 = r.get(3)?;
                if !is_valid_pending_send_kind(kind) {
                    if warn_unknown {
                        crate::mc1_log!(tracing::Level::WARN, "skipping pending send with unknown kind", pub kind = kind);
                    }
                    return Ok(None);
                }
                Ok(Some(map_pending_send_row(r)?))
            })?;
            Ok(rows.into_iter().flatten().collect())
        })
    }

    pub fn prepare_pending_send_attempt(
        &self,
        message_id: UuidBytes,
    ) -> Result<Option<(UuidBytes, i64)>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((ps_id, radio_id, kind, is_resend, is_single_attempt, attempt_count)) = query_opt(
                tx,
                "SELECT id, radio_id, kind_raw_value, is_resend, is_single_attempt, attempt_count FROM pending_sends WHERE message_id = ?1 AND ack_deadline IS NULL ORDER BY sequence ASC LIMIT 1;",
                [&message_id[..]],
                |r| Ok((blob_uuid(r, 0)?, blob_uuid(r, 1)?, r.get::<_, i64>(2)?, r.get::<_, bool>(3)?, r.get::<_, bool>(4)?, r.get::<_, Option<i64>>(5)?)),
            )? else { return Ok(None); };
            if kind == PENDING_SEND_KIND_DM && attempt_count == Some(INITIAL_ATTEMPT_COUNT) && !is_resend && !is_single_attempt {
                tx.execute("UPDATE messages SET status_raw_value = ?3 WHERE id = ?1 AND radio_id = ?2 AND reaction_target_message_id IS NULL AND status_raw_value = ?4;", params![&message_id[..], &radio_id[..], MESSAGE_STATUS_PENDING, MESSAGE_STATUS_FAILED])?;
            }
            let next_count = attempt_count.unwrap_or(INITIAL_ATTEMPT_COUNT).saturating_add(1);
            tx.execute("UPDATE pending_sends SET attempt_count = ?2 WHERE id = ?1;", params![&ps_id[..], next_count])?;
            Ok(Some((ps_id, next_count)))
        })
    }

    pub fn has_pending_send_for_message(
        &self,
        message_id: UuidBytes,
    ) -> Result<bool, StorageError> {
        self.has_pending_send(message_id)
    }
}

fn query_msg_status_tx(
    tx: &Transaction<'_>,
    message_id: UuidBytes,
) -> Result<Option<i64>, StorageError> {
    query_opt(
        tx,
        "SELECT status_raw_value FROM messages WHERE id = ?1 LIMIT 1;",
        [&message_id[..]],
        |r| Ok(r.get::<_, i64>(0)?),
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
            if query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM message_repeats WHERE message_id = ?1 AND path_nodes = ?2);",
                params![&message_id[..], path_nodes],
            )? {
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

pub const REMINDER_UNREAD_COUNT: i64 = 1;

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct FailedSendConversationKeys {
    pub contact_ids: BTreeSet<UuidBytes>,
    pub channel_ids: BTreeSet<UuidBytes>,
    pub room_session_ids: BTreeSet<UuidBytes>,
}

fn set_read_state(
    store: &SqliteStore,
    id: UuidBytes,
    is_read: bool,
    read_sql: &str,
    unread_sql: &str,
    missing: StorageError,
) -> Result<(), StorageError> {
    store.with_write_tx(|tx| {
        let changed = if is_read {
            tx.execute(read_sql, [&id[..]])?
        } else {
            tx.execute(unread_sql, params![&id[..], REMINDER_UNREAD_COUNT])?
        };
        if changed == 0 {
            return Err(missing);
        }
        Ok(())
    })
}

impl SqliteStore {
    pub fn set_contact_read_state(
        &self,
        contact_id: UuidBytes,
        is_read: bool,
    ) -> Result<(), StorageError> {
        set_read_state(
            self,
            contact_id,
            is_read,
            "UPDATE contacts SET unread_count = 0, unread_mention_count = 0 WHERE id = ?1;",
            "UPDATE contacts SET unread_count = MAX(unread_count, ?2) WHERE id = ?1;",
            StorageError::ContactNotFound,
        )
    }

    pub fn set_channel_read_state(
        &self,
        channel_id: UuidBytes,
        is_read: bool,
    ) -> Result<(), StorageError> {
        set_read_state(
            self,
            channel_id,
            is_read,
            "UPDATE channels SET unread_count = 0, unread_mention_count = 0 WHERE id = ?1;",
            "UPDATE channels SET unread_count = MAX(unread_count, ?2) WHERE id = ?1;",
            StorageError::ChannelNotFound,
        )
    }

    pub fn set_room_read_state(
        &self,
        session_id: UuidBytes,
        is_read: bool,
    ) -> Result<(), StorageError> {
        set_read_state(
            self,
            session_id,
            is_read,
            "UPDATE remote_node_sessions SET unread_count = 0 WHERE id = ?1;",
            "UPDATE remote_node_sessions SET unread_count = MAX(unread_count, ?2) WHERE id = ?1;",
            StorageError::RemoteNodeSessionNotFound,
        )
    }

    pub fn fetch_failed_send_conversation_keys(
        &self,
        radio_id: UuidBytes,
    ) -> Result<FailedSendConversationKeys, StorageError> {
        self.with_read_tx(|tx| {
            let (mut contact_ids, mut ch_indices) = (BTreeSet::new(), BTreeSet::new());
            for (cid, ch_idx) in query_all(tx, "SELECT contact_id, channel_index FROM messages WHERE radio_id = ?1 AND status_raw_value = ?2 AND direction_raw_value = ?3 AND failure_seen = 0;", params![&radio_id[..], MESSAGE_STATUS_FAILED, MESSAGE_DIRECTION_OUTGOING], |r| Ok((opt_blob_uuid(r, 0)?, r.get::<_, Option<u8>>(1)?)))? {
                contact_ids.extend(cid);
                ch_indices.extend(ch_idx);
            }
            let channel_ids = if ch_indices.is_empty() {
                BTreeSet::new()
            } else {
                query_all(tx, "SELECT id, channel_index FROM channels WHERE radio_id = ?1;", [&radio_id[..]], |r| Ok((blob_uuid(r, 0)?, r.get::<_, u8>(1)?)))?
                    .into_iter().filter(|(_, idx)| ch_indices.contains(idx)).map(|(id, _)| id).collect()
            };
            let session_ids = query_all(tx, "SELECT id FROM remote_node_sessions WHERE radio_id = ?1;", [&radio_id[..]], |r| Ok(blob_uuid(r, 0)?))?;
            let mut room_session_ids = BTreeSet::new();
            for chunk in session_ids.chunks(CHUNK_BIND_LIMIT) {
                let sql = format!("SELECT DISTINCT session_id FROM room_messages WHERE status_raw_value = ?1 AND is_from_self != 0 AND failure_seen = 0 AND session_id IN ({});", sql_placeholders(chunk.len(), 2));
                let vals = std::iter::once(Value::Integer(MESSAGE_STATUS_FAILED)).chain(chunk.iter().map(|s| Value::Blob(s.to_vec())));
                room_session_ids.extend(query_all(tx, &sql, rusqlite::params_from_iter(vals), |r| Ok(blob_uuid(r, 0)?))?);
            }
            Ok(FailedSendConversationKeys { contact_ids, channel_ids, room_session_ids })
        })
    }

    pub fn mark_failed_sends_seen_for_contact(
        &self,
        contact_id: UuidBytes,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE messages SET failure_seen = 1 WHERE contact_id = ?1 AND status_raw_value = ?2 AND direction_raw_value = ?3 AND failure_seen = 0;",
            params![&contact_id[..], MESSAGE_STATUS_FAILED, MESSAGE_DIRECTION_OUTGOING],
        )?;
        Ok(())
    }

    pub fn mark_failed_sends_seen_for_channel(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE messages SET failure_seen = 1 WHERE radio_id = ?1 AND channel_index = ?2 AND status_raw_value = ?3 AND direction_raw_value = ?4 AND failure_seen = 0;",
            params![&radio_id[..], channel_index, MESSAGE_STATUS_FAILED, MESSAGE_DIRECTION_OUTGOING],
        )?;
        Ok(())
    }

    pub fn mark_failed_sends_seen_for_room(
        &self,
        room_session_id: UuidBytes,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE room_messages SET failure_seen = 1 WHERE session_id = ?1 AND status_raw_value = ?2 AND is_from_self != 0 AND failure_seen = 0;",
            params![&room_session_id[..], MESSAGE_STATUS_FAILED],
        )?;
        Ok(())
    }
}
