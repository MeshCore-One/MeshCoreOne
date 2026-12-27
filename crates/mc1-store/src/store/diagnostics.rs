use crate::backup::dto::{
    NeighborSnapshotEntryDto, NodeStatusSnapshotDto, SavedTracePathDto, TelemetrySnapshotEntryDto,
    TracePathRunDto,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    DebugLogEntryDto, NodeStatusMetrics, RxLogEntryDto, blob_uuid, check_finite, check_opt_finite,
    clamp_sql_limit,
    messages::{MESSAGE_DIRECTION_INCOMING, UPDATE_MESSAGE_REGION_SQL},
    reactions::is_incoming_channel_datagram,
};
use mc1_codecs::grapheme::truncate_graphemes;
use meshcore::{PayloadType, RouteType, calculate_packet_hash, encode_hex_lower as hex_lower};
use rusqlite::{Connection, OptionalExtension, Row, Transaction, TransactionBehavior, params};
use std::collections::{BTreeMap, BTreeSet};

pub const RX_LOG_KEEP_COUNT: usize = 1_000;
pub const RX_LOG_PRUNE_THRESHOLD: usize = 100;

pub(crate) const RX_LOG_INSERT_SQL: &str = "INSERT OR REPLACE INTO rx_log_entries (id, radio_id, received_at, snr, rssi, route_type, payload_type, payload_version, transport_code, path_length, path_nodes, packet_payload, raw_payload, packet_hash, channel_index, channel_name, decrypt_status, from_contact_name, to_contact_name, sender_timestamp, region_scope, region_scope_matches_json, payload_type_bits, decoded_text, datagram_data_type, datagram_data) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26);";

macro_rules! rx_log_params {
    ($row:expr, $matches_json:expr) => {
        params![
            &$row.id[..],
            &$row.radio_id[..],
            $row.received_at,
            $row.snr,
            $row.rssi,
            $row.route_type,
            $row.payload_type,
            $row.payload_version,
            $row.transport_code.as_deref(),
            $row.path_length,
            &$row.path_nodes,
            &$row.packet_payload,
            &$row.raw_payload,
            &$row.packet_hash,
            $row.channel_index,
            $row.channel_name.as_deref(),
            $row.decrypt_status,
            $row.from_contact_name.as_deref(),
            $row.to_contact_name.as_deref(),
            $row.sender_timestamp,
            $row.region_scope.as_deref(),
            $matches_json,
            $row.payload_type_bits,
            $row.decoded_text.as_deref(),
            $row.datagram_data_type.map(i64::from),
            $row.datagram_data.as_deref(),
        ]
    };
}
pub(crate) fn insert_rx_log_row_tx(
    tx: &Transaction<'_>,
    row: &RxLogEntryDto,
) -> Result<(), StorageError> {
    let matches_json = serde_json::to_string(&row.region_scope_matches)?;
    tx.execute(RX_LOG_INSERT_SQL, rx_log_params!(row, &matches_json))?;
    Ok(())
}

pub const DECRYPT_STATUS_NOT_APPLICABLE: i64 = 0;
pub const DECRYPT_STATUS_NO_MATCHING_KEY: i64 = 1;
pub const DECRYPT_STATUS_HMAC_FAILED: i64 = 2;
pub const DECRYPT_STATUS_DECRYPT_FAILED: i64 = 3;
pub const DECRYPT_STATUS_SUCCESS: i64 = 4;
pub const DECRYPT_STATUS_PENDING: i64 = 5;
pub const DECRYPT_STATUS_DM_NO_MATCHING_KEY: i64 = 6;

macro_rules! rx_log_sql {
    ($tail:literal) => {
        concat!(
            "SELECT id, radio_id, received_at, snr, rssi, route_type, payload_type, ",
            "payload_version, transport_code, path_length, path_nodes, packet_payload, raw_payload, ",
            "packet_hash, channel_index, channel_name, decrypt_status, from_contact_name, to_contact_name, ",
            "sender_timestamp, region_scope, region_scope_matches_json, payload_type_bits, ",
            "decoded_text, datagram_data_type, datagram_data ",
            "FROM rx_log_entries ",
            $tail
        )
    };
}

pub(crate) const RX_LOG_FETCH_SQL: &str =
    rx_log_sql!("WHERE radio_id = ?1 ORDER BY received_at DESC LIMIT ?2;");
pub(crate) const RX_LOG_FETCH_PAGE_SQL: &str =
    rx_log_sql!("WHERE radio_id = ?1 ORDER BY received_at DESC LIMIT ?2 OFFSET ?3;");
pub(crate) const RX_LOG_FIND_CHANNEL_SQL: &str = rx_log_sql!(
    "WHERE radio_id = ?1 AND channel_index = ?2 AND sender_timestamp = ?3 ORDER BY received_at DESC LIMIT 1;"
);
pub(crate) const RX_LOG_FIND_DM_SQL: &str = rx_log_sql!(
    "WHERE radio_id = ?1 AND channel_index IS NULL AND sender_timestamp = ?2 AND payload_type = ?3 ORDER BY received_at DESC LIMIT 1;"
);
pub(crate) const RX_LOG_FETCH_CHANNEL_STS_SQL: &str = rx_log_sql!(
    "WHERE radio_id = ?1 AND channel_index = ?2 AND sender_timestamp = ?3 ORDER BY received_at ASC;"
);
pub(crate) const RX_LOG_FETCH_WINDOW_SQL: &str = rx_log_sql!(
    "WHERE radio_id = ?1 AND channel_index = ?2 AND payload_type = ?3 AND received_at >= ?4 AND received_at <= ?5 ORDER BY received_at ASC;"
);
pub(crate) const RX_LOG_FETCH_DECRYPT_STATUS_SQL: &str =
    rx_log_sql!("WHERE radio_id = ?1 AND decrypt_status = ?2 ORDER BY received_at ASC;");
pub(crate) const RX_LOG_FETCH_TRANSPORT_CODE_SQL: &str = rx_log_sql!(
    "WHERE radio_id = ?1 AND route_type IN (0, 1) AND transport_code IS NOT NULL ORDER BY received_at DESC LIMIT ?2;"
);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RxLogDecryptionUpdate {
    pub id: UuidBytes,
    pub channel_index: Option<u8>,
    pub channel_name: Option<String>,
    pub sender_timestamp: Option<u32>,
    pub decoded_text: Option<String>,
    pub datagram_data_type: Option<u16>,
    pub datagram_data: Option<Vec<u8>>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RxLogRegionUpdate {
    pub id: UuidBytes,
    pub region_scope: Option<String>,
    pub region_scope_matches: Vec<String>,
}

pub fn compute_packet_hash(payload_type_bits: u8, path_len: u8, packet_payload: &[u8]) -> String {
    hex_lower(&calculate_packet_hash(
        payload_type_bits,
        path_len,
        packet_payload,
    ))
}

fn map_rx_log_row(row: &Row<'_>) -> Result<RxLogEntryDto, StorageError> {
    let matches_json: String = row.get(21)?;
    let region_scope_matches: Vec<String> = serde_json::from_str(&matches_json)?;
    let datagram_data_type: Option<u16> = row
        .get::<_, Option<i64>>(24)?
        .and_then(|v| u16::try_from(v).ok());
    let payload_type: i64 = row.get(6)?;
    let path_length: i64 = row.get(9)?;
    let packet_payload: Vec<u8> = row.get(11)?;
    let summary = meshcore::parse_rx_log_packet_summary(
        u8::try_from(payload_type).unwrap_or(u8::MAX),
        u8::try_from(path_length).unwrap_or(meshcore::FLOOD_PATH_LEN_SENTINEL),
        &packet_payload,
    );
    crate::db::row_dto!(row => RxLogEntryDto {
        id: u 0, radio_id: u 1, received_at: g 2, snr: g 3, rssi: g 4, route_type: g 5,
        payload_type = payload_type, payload_version: g 7, transport_code: g 8,
        path_length = path_length, path_nodes: g 10, packet_payload = packet_payload,
        raw_payload: g 12, packet_hash: g 13, channel_index: g 14, channel_name: g 15,
        decrypt_status: g 16, from_contact_name: g 17, to_contact_name: g 18,
        sender_timestamp: g 19, region_scope: g 20, region_scope_matches = region_scope_matches,
        payload_type_bits: g 22, decoded_text: g 23, datagram_data_type = datagram_data_type,
        datagram_data: g 25, summary = summary,
    })
}

fn query_rx_rows(
    conn: &Connection,
    sql: &str,
    params: impl rusqlite::Params,
) -> Result<Vec<RxLogEntryDto>, StorageError> {
    query_all(conn, sql, params, map_rx_log_row)
}

impl SqliteStore {
    pub fn save_rx_log_entry(&self, entry: RxLogEntryDto) -> Result<(), StorageError> {
        check_finite(entry.received_at, "received_at")?;
        check_opt_finite(entry.snr, "snr")?;
        let mut writer = self.writer.lock().map_err(|_| StorageError::PoisonedLock)?;
        let crate::db::pool::WriterState {
            conn,
            rx_log_inserts,
            ..
        } = &mut *writer;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        insert_rx_log_row_tx(&tx, &entry)?;
        let next_count = rx_log_inserts
            .get(&entry.radio_id)
            .copied()
            .unwrap_or(0)
            .saturating_add(1);
        let should_prune = next_count >= RX_LOG_PRUNE_THRESHOLD;
        if should_prune {
            let disk_count: i64 = tx.query_row(
                "SELECT COUNT(*) FROM rx_log_entries WHERE radio_id = ?1;",
                [&entry.radio_id[..]],
                |r| r.get(0),
            )?;
            let count = disk_count.max(0) as usize;
            if count > RX_LOG_KEEP_COUNT {
                tx.execute(
                    "DELETE FROM rx_log_entries WHERE rowid IN (SELECT rowid FROM rx_log_entries WHERE radio_id = ?1 ORDER BY received_at ASC, rowid ASC LIMIT ?2);",
                    params![&entry.radio_id[..], clamp_sql_limit(count - RX_LOG_KEEP_COUNT)],
                )?;
            }
        }
        tx.commit()?;
        rx_log_inserts.insert(entry.radio_id, if should_prune { 0 } else { next_count });
        Ok(())
    }

    pub fn fetch_rx_log_entries(
        &self,
        radio_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<RxLogEntryDto>, StorageError> {
        self.fetch_rx_log_entries_page(radio_id, limit, 0)
    }

    pub fn fetch_rx_log_entries_page(
        &self,
        radio_id: UuidBytes,
        limit: usize,
        offset: usize,
    ) -> Result<Vec<RxLogEntryDto>, StorageError> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        self.with_read(|conn| {
            if offset == 0 {
                query_rx_rows(
                    conn,
                    RX_LOG_FETCH_SQL,
                    params![&radio_id[..], clamp_sql_limit(limit)],
                )
            } else {
                query_rx_rows(
                    conn,
                    RX_LOG_FETCH_PAGE_SQL,
                    params![
                        &radio_id[..],
                        clamp_sql_limit(limit),
                        clamp_sql_limit(offset)
                    ],
                )
            }
        })
    }

    pub fn count_rx_log_entries(&self, radio_id: UuidBytes) -> Result<usize, StorageError> {
        self.with_read(|conn| {
            let count: i64 = conn.query_row(
                "SELECT COUNT(*) FROM rx_log_entries WHERE radio_id = ?1;",
                [&radio_id[..]],
                |r| r.get(0),
            )?;
            Ok(count.max(0) as usize)
        })
    }

    pub fn clear_rx_log_entries(&self, radio_id: UuidBytes) -> Result<(), StorageError> {
        let mut writer = self.writer.lock().map_err(|_| StorageError::PoisonedLock)?;
        let tx = writer
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute(
            "DELETE FROM rx_log_entries WHERE radio_id = ?1;",
            [&radio_id[..]],
        )?;
        tx.commit()?;
        writer.rx_log_inserts.remove(&radio_id);
        Ok(())
    }

    pub fn find_rx_log_entry(
        &self,
        radio_id: UuidBytes,
        channel_index: Option<u8>,
        sender_timestamp: u32,
    ) -> Result<Option<RxLogEntryDto>, StorageError> {
        let ts_i64 = i64::from(sender_timestamp);
        self.with_read(|conn| {
            if let Some(ch_idx) = channel_index {
                query_opt(
                    conn,
                    RX_LOG_FIND_CHANNEL_SQL,
                    params![&radio_id[..], i64::from(ch_idx), ts_i64],
                    map_rx_log_row,
                )
            } else {
                let text_type = i64::from(PayloadType::TextMessage.as_byte());
                query_opt(
                    conn,
                    RX_LOG_FIND_DM_SQL,
                    params![&radio_id[..], ts_i64, text_type],
                    map_rx_log_row,
                )
            }
        })
    }

    pub fn fetch_rx_log_entries_for_channel_sender_ts(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
        sender_timestamp: u32,
    ) -> Result<Vec<RxLogEntryDto>, StorageError> {
        self.with_read(|conn| {
            query_rx_rows(
                conn,
                RX_LOG_FETCH_CHANNEL_STS_SQL,
                params![
                    &radio_id[..],
                    i64::from(channel_index),
                    i64::from(sender_timestamp)
                ],
            )
        })
    }

    pub fn fetch_rx_log_entries_in_window(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
        payload_type: u8,
        earliest: f64,
        latest: f64,
    ) -> Result<Vec<RxLogEntryDto>, StorageError> {
        check_finite(earliest, "earliest")?;
        check_finite(latest, "latest")?;
        self.with_read(|conn| {
            query_rx_rows(
                conn,
                RX_LOG_FETCH_WINDOW_SQL,
                params![
                    &radio_id[..],
                    i64::from(channel_index),
                    i64::from(payload_type),
                    earliest,
                    latest
                ],
            )
        })
    }

    pub fn fetch_entries_by_decrypt_status(
        &self,
        radio_id: UuidBytes,
        status: i64,
    ) -> Result<Vec<RxLogEntryDto>, StorageError> {
        self.with_read(|conn| {
            query_rx_rows(
                conn,
                RX_LOG_FETCH_DECRYPT_STATUS_SQL,
                params![&radio_id[..], status],
            )
        })
    }

    pub fn batch_update_rx_log_decryption(
        &self,
        updates: &[RxLogDecryptionUpdate],
    ) -> Result<(), StorageError> {
        if updates.is_empty() {
            return Ok(());
        }
        self.with_write_tx(|tx| {
            let mut stmt = tx.prepare(
                "UPDATE rx_log_entries
                 SET channel_index = ?2, channel_name = ?3,
                     decrypt_status = ?4, sender_timestamp = ?5,
                     decoded_text = ?6, datagram_data_type = ?7, datagram_data = ?8
                 WHERE id = ?1;",
            )?;
            for u in updates {
                stmt.execute(params![
                    &u.id[..],
                    u.channel_index.map(i64::from),
                    u.channel_name.as_deref(),
                    DECRYPT_STATUS_SUCCESS,
                    u.sender_timestamp.map(i64::from),
                    u.decoded_text.as_deref(),
                    u.datagram_data_type.map(i64::from),
                    u.datagram_data.as_deref(),
                ])?;
            }
            Ok(())
        })
    }

    pub fn fetch_entries_with_transport_code(
        &self,
        radio_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<RxLogEntryDto>, StorageError> {
        self.with_read(|conn| {
            query_rx_rows(
                conn,
                RX_LOG_FETCH_TRANSPORT_CODE_SQL,
                params![&radio_id[..], clamp_sql_limit(limit)],
            )
        })
    }

    pub fn batch_update_rx_log_region(
        &self,
        updates: &[RxLogRegionUpdate],
    ) -> Result<(), StorageError> {
        if updates.is_empty() {
            return Ok(());
        }
        self.with_write_tx(|tx| {
            let mut stmt = tx.prepare(
                "UPDATE rx_log_entries
                 SET region_scope = ?2, region_scope_matches_json = ?3
                 WHERE id = ?1;",
            )?;
            for u in updates {
                let matches_json = serde_json::to_string(&u.region_scope_matches)?;
                stmt.execute(params![&u.id[..], u.region_scope.as_deref(), &matches_json,])?;
            }
            Ok(())
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelMessageRegionUpdate {
    pub channel_index: u8,
    pub sender_timestamp: u32,
    pub region_scope: Option<String>,
    pub region_scope_matches: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DmMessageRegionUpdate {
    pub sender_prefix_byte: u8,
    pub sender_timestamp: u32,
    pub region_scope: Option<String>,
    pub region_scope_matches: Vec<String>,
}

struct ChannelRegionCandidate {
    id: UuidBytes,
    text: String,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<String>,
    deduplication_key: Option<String>,
}

fn map_channel_candidate(row: &Row<'_>) -> Result<ChannelRegionCandidate, StorageError> {
    crate::db::row_dto!(row => ChannelRegionCandidate {
        id: u 0, text: g 1, sender_timestamp: g 2, sender_node_name: g 3, deduplication_key: g 4,
    })
}

pub(crate) const CHANNEL_REGION_PROBE_SENDER_TS_SQL: &str = "SELECT id, text, sender_timestamp, sender_node_name, deduplication_key FROM messages WHERE radio_id = ?1 AND channel_index = ?2 AND sender_timestamp = ?3 AND direction_raw_value = ?4;";
pub(crate) const CHANNEL_REGION_PROBE_WIRE_TS_SQL: &str = "SELECT id, text, sender_timestamp, sender_node_name, deduplication_key FROM messages WHERE radio_id = ?1 AND channel_index = ?2 AND timestamp = ?3 AND +sender_timestamp IS NULL AND direction_raw_value = ?4;";
pub(crate) const DM_REGION_PROBE_SENDER_TS_SQL: &str = "SELECT id, sender_key_prefix FROM messages WHERE radio_id = ?1 AND channel_index IS NULL AND sender_timestamp = ?2 AND direction_raw_value = ?3;";
pub(crate) const DM_REGION_PROBE_WIRE_TS_SQL: &str = "SELECT id, sender_key_prefix FROM messages WHERE radio_id = ?1 AND channel_index IS NULL AND timestamp = ?2 AND +sender_timestamp IS NULL AND direction_raw_value = ?3;";

impl SqliteStore {
    pub fn batch_update_channel_message_region(
        &self,
        radio_id: UuidBytes,
        updates: &[ChannelMessageRegionUpdate],
    ) -> Result<Vec<UuidBytes>, StorageError> {
        self.batch_update_region_impl(
            updates,
            CHANNEL_REGION_PROBE_SENDER_TS_SQL,
            CHANNEL_REGION_PROBE_WIRE_TS_SQL,
            |u| {
                (
                    vec![
                        rusqlite::types::Value::Blob(radio_id.to_vec()),
                        rusqlite::types::Value::Integer(i64::from(u.channel_index)),
                        rusqlite::types::Value::Integer(i64::from(u.sender_timestamp)),
                        rusqlite::types::Value::Integer(MESSAGE_DIRECTION_INCOMING),
                    ],
                    &u.region_scope,
                    &u.region_scope_matches,
                )
            },
            map_channel_candidate,
            |u, c| {
                (!is_incoming_channel_datagram(
                    u.channel_index,
                    &c.text,
                    c.sender_timestamp,
                    c.sender_node_name.as_deref(),
                    c.deduplication_key.as_deref(),
                ))
                .then_some(c.id)
            },
        )
    }

    pub fn batch_update_dm_message_region(
        &self,
        radio_id: UuidBytes,
        updates: &[DmMessageRegionUpdate],
    ) -> Result<Vec<UuidBytes>, StorageError> {
        self.batch_update_region_impl(
            updates,
            DM_REGION_PROBE_SENDER_TS_SQL,
            DM_REGION_PROBE_WIRE_TS_SQL,
            |u| {
                (
                    vec![
                        rusqlite::types::Value::Blob(radio_id.to_vec()),
                        rusqlite::types::Value::Integer(i64::from(u.sender_timestamp)),
                        rusqlite::types::Value::Integer(MESSAGE_DIRECTION_INCOMING),
                    ],
                    &u.region_scope,
                    &u.region_scope_matches,
                )
            },
            |r| Ok((blob_uuid(r, 0)?, r.get::<_, Option<Vec<u8>>>(1)?)),
            |u, (id, prefix_opt)| {
                (prefix_opt.as_deref().and_then(|p| p.first().copied())
                    == Some(u.sender_prefix_byte))
                .then_some(*id)
            },
        )
    }

    fn batch_update_region_impl<'u, U, C>(
        &self,
        updates: &'u [U],
        sql_sts: &str,
        sql_ts: &str,
        args: impl Fn(
            &'u U,
        ) -> (
            Vec<rusqlite::types::Value>,
            &'u Option<String>,
            &'u Vec<String>,
        ),
        map_cand: impl Fn(&rusqlite::Row<'_>) -> Result<C, StorageError>,
        accept_id: impl Fn(&U, &C) -> Option<UuidBytes>,
    ) -> Result<Vec<UuidBytes>, StorageError> {
        if updates.is_empty() {
            return Ok(Vec::new());
        }
        self.with_write_tx(|tx| {
            let (mut probe_sts, mut probe_ts) = (tx.prepare(sql_sts)?, tx.prepare(sql_ts)?);
            let mut upd = tx.prepare(UPDATE_MESSAGE_REGION_SQL)?;
            let mut touched = Vec::new();
            for u in updates {
                let (vals, scope, matches) = args(u);
                let matches_json = serde_json::to_string(matches)?;
                for stmt in [&mut probe_sts, &mut probe_ts] {
                    let mut rows = stmt.query(rusqlite::params_from_iter(vals.iter()))?;
                    while let Some(r) = rows.next()? {
                        let cand = map_cand(r)?;
                        if let Some(id) = accept_id(u, &cand) {
                            upd.execute(params![
                                &id[..],
                                scope.as_deref(),
                                &matches_json,
                                i64::from(RouteType::TcFlood.as_byte())
                            ])?;
                            touched.push(id);
                        }
                    }
                }
            }
            Ok(touched)
        })
    }
}

pub const DEBUG_LOG_MAX_MESSAGE_GRAPHEMES: usize = 4_000;
pub const DEBUG_LOG_RETENTION_SECS: f64 = 604_800.0;
pub const DEBUG_LOG_MAX_ENTRIES: usize = 5_000;

pub const DEBUG_LOG_LEVEL_DEBUG: i64 = 0;
pub const DEBUG_LOG_LEVEL_INFO: i64 = 1;
pub const DEBUG_LOG_LEVEL_NOTICE: i64 = 2;
pub const DEBUG_LOG_LEVEL_WARNING: i64 = 3;
pub const DEBUG_LOG_LEVEL_ERROR: i64 = 4;
pub const DEBUG_LOG_LEVEL_FAULT: i64 = 5;

pub fn truncate_debug_log_message(message: &str) -> &str {
    truncate_graphemes(message, DEBUG_LOG_MAX_MESSAGE_GRAPHEMES)
}

fn map_debug_log_row(row: &Row<'_>) -> Result<DebugLogEntryDto, StorageError> {
    crate::db::row_dto!(row => DebugLogEntryDto {
        id: u 0, timestamp: g 1, level: g 2, subsystem: g 3, category: g 4, message: g 5,
    })
}

impl SqliteStore {
    pub fn save_debug_log_entries(&self, entries: &[DebugLogEntryDto]) -> Result<(), StorageError> {
        if entries.is_empty() {
            return Ok(());
        }
        for dto in entries {
            check_finite(dto.timestamp, "timestamp")?;
        }
        self.with_write_tx(|tx| {
            let mut stmt = tx.prepare("INSERT INTO debug_log_entries (id, timestamp, level, subsystem, category, message) VALUES (?1, ?2, ?3, ?4, ?5, ?6);")?;
            for dto in entries {
                stmt.execute(params![&dto.id[..], dto.timestamp, dto.level, &dto.subsystem, &dto.category, truncate_debug_log_message(&dto.message)])?;
            }
            Ok(())
        })
    }

    pub fn fetch_debug_log_entries(
        &self,
        since: f64,
        limit: usize,
    ) -> Result<Vec<DebugLogEntryDto>, StorageError> {
        check_finite(since, "since")?;
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT id, timestamp, level, subsystem, category, message FROM debug_log_entries WHERE timestamp >= ?1 ORDER BY timestamp DESC LIMIT ?2;",
                params![since, clamp_sql_limit(limit)],
                map_debug_log_row,
            )
        })
    }

    pub fn count_debug_log_entries(&self) -> Result<usize, StorageError> {
        self.with_read(|conn| {
            let count: i64 =
                conn.query_row("SELECT COUNT(*) FROM debug_log_entries;", [], |r| r.get(0))?;
            Ok(count.max(0) as usize)
        })
    }

    pub fn prune_debug_log_entries(
        &self,
        older_than: f64,
        keep_count: usize,
    ) -> Result<(), StorageError> {
        check_finite(older_than, "older_than")?;
        self.with_write_tx(|tx| {
            tx.execute("DELETE FROM debug_log_entries WHERE timestamp < ?1;", [older_than])?;
            tx.execute("DELETE FROM debug_log_entries WHERE rowid IN (SELECT rowid FROM debug_log_entries ORDER BY timestamp ASC, rowid ASC LIMIT MAX(0, (SELECT COUNT(*) FROM debug_log_entries) - ?1));", [clamp_sql_limit(keep_count)])?;
            Ok(())
        })
    }

    pub fn clear_debug_log_entries(&self) -> Result<(), StorageError> {
        let _ = self.exec_write("DELETE FROM debug_log_entries;", [])?;
        Ok(())
    }
}

pub const MAX_TRACE_PATH_RUNS_PER_PATH: usize = 100;

pub(crate) const TRACE_PATHS_BY_RADIO_SQL: &str = "SELECT id, radio_id, name, path_bytes, hash_size, created_date FROM saved_trace_paths WHERE radio_id = ?1 ORDER BY created_date DESC;";
const TRACE_PATH_BY_ID_SQL: &str = "SELECT id, radio_id, name, path_bytes, hash_size, created_date FROM saved_trace_paths WHERE id = ?1 LIMIT 1;";
const TRACE_RUNS_FOR_PATH_SQL: &str = "SELECT id, date, success, round_trip_ms, hops_data, end_snr FROM trace_path_runs WHERE saved_path_id = ?1 ORDER BY date DESC, id DESC LIMIT ?2;";
const TRACE_RUNS_FOR_RADIO_SQL: &str = "SELECT r.saved_path_id, r.id, r.date, r.success, r.round_trip_ms, r.hops_data, r.end_snr FROM trace_path_runs r INNER JOIN saved_trace_paths p ON p.id = r.saved_path_id WHERE p.radio_id = ?1 ORDER BY r.date DESC, r.id DESC;";

pub(crate) fn map_trace_run_row(
    row: &Row<'_>,
    offset: usize,
) -> Result<TracePathRunDto, StorageError> {
    let hops_blob: Vec<u8> = row.get(offset + 4)?;
    let hops_snr: Vec<f64> = serde_json::from_slice(&hops_blob)?;
    Ok(TracePathRunDto {
        id: blob_uuid(row, offset)?,
        date: row.get(offset + 1)?,
        success: row.get(offset + 2)?,
        round_trip_ms: row.get(offset + 3)?,
        hops_snr,
        end_snr: row.get(offset + 5)?,
    })
}

fn fetch_runs_for_path_conn(
    conn: &Connection,
    path_id: &UuidBytes,
) -> Result<Vec<TracePathRunDto>, StorageError> {
    let mut runs = query_all(
        conn,
        TRACE_RUNS_FOR_PATH_SQL,
        params![&path_id[..], clamp_sql_limit(MAX_TRACE_PATH_RUNS_PER_PATH)],
        |r| map_trace_run_row(r, 0),
    )?;
    runs.reverse();
    Ok(runs)
}

struct TracePathHead {
    id: UuidBytes,
    radio_id: UuidBytes,
    name: String,
    path_bytes: Vec<u8>,
    hash_size: i64,
    created_date: f64,
}

impl TracePathHead {
    fn into_dto(self, runs: Vec<TracePathRunDto>) -> SavedTracePathDto {
        SavedTracePathDto {
            id: self.id,
            radio_id: self.radio_id,
            name: self.name,
            path_bytes: self.path_bytes,
            hash_size: self.hash_size,
            created_date: self.created_date,
            runs,
        }
    }
}

fn map_trace_path_head(row: &Row<'_>) -> Result<TracePathHead, StorageError> {
    crate::db::row_dto!(row => TracePathHead {
        id: u 0, radio_id: u 1, name: g 2, path_bytes: g 3, hash_size: g 4, created_date: g 5,
    })
}

fn insert_trace_run_tx(
    tx: &Transaction<'_>,
    saved_path_id: &UuidBytes,
    run: &TracePathRunDto,
) -> Result<(), StorageError> {
    check_finite(run.date, "run.date")?;
    for &snr in &run.hops_snr {
        check_finite(snr, "run.hops_snr")?;
    }
    if let Some(end_snr) = run.end_snr {
        check_finite(end_snr, "run.end_snr")?;
    }
    let hops_data = serde_json::to_vec(&run.hops_snr)?;
    tx.execute(
        "INSERT INTO trace_path_runs (id, saved_path_id, date, success, round_trip_ms, hops_data, end_snr)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7);",
        params![
            &run.id[..],
            &saved_path_id[..],
            run.date,
            run.success,
            run.round_trip_ms,
            &hops_data,
            run.end_snr,
        ],
    )?;
    tx.execute(
        "DELETE FROM trace_path_runs
         WHERE saved_path_id = ?1
           AND id NOT IN (
               SELECT id FROM trace_path_runs
               WHERE saved_path_id = ?1
               ORDER BY date DESC, id DESC
               LIMIT ?2
           );",
        params![
            &saved_path_id[..],
            clamp_sql_limit(MAX_TRACE_PATH_RUNS_PER_PATH)
        ],
    )?;
    Ok(())
}

impl SqliteStore {
    pub fn fetch_saved_trace_paths(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<SavedTracePathDto>, StorageError> {
        self.with_read_tx(|tx| {
            let heads = query_all(
                tx,
                TRACE_PATHS_BY_RADIO_SQL,
                [&radio_id[..]],
                map_trace_path_head,
            )?;
            if heads.is_empty() {
                return Ok(Vec::new());
            }
            let mut runs_by_path: BTreeMap<UuidBytes, Vec<TracePathRunDto>> = BTreeMap::new();
            for (saved_path_id, run) in
                query_all(tx, TRACE_RUNS_FOR_RADIO_SQL, [&radio_id[..]], |r| {
                    Ok((blob_uuid(r, 0)?, map_trace_run_row(r, 1)?))
                })?
            {
                let entry = runs_by_path.entry(saved_path_id).or_default();
                if entry.len() < MAX_TRACE_PATH_RUNS_PER_PATH {
                    entry.push(run);
                }
            }
            Ok(heads
                .into_iter()
                .map(|h| {
                    let mut runs = runs_by_path.remove(&h.id).unwrap_or_default();
                    runs.reverse();
                    h.into_dto(runs)
                })
                .collect())
        })
    }

    pub fn fetch_saved_trace_path(
        &self,
        id: UuidBytes,
    ) -> Result<Option<SavedTracePathDto>, StorageError> {
        self.with_read_tx(|tx| {
            let Some(h) = query_opt(tx, TRACE_PATH_BY_ID_SQL, [&id[..]], map_trace_path_head)?
            else {
                return Ok(None);
            };
            let runs = fetch_runs_for_path_conn(tx, &h.id)?;
            Ok(Some(h.into_dto(runs)))
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn create_saved_trace_path(
        &self,
        radio_id: UuidBytes,
        name: &str,
        path_bytes: &[u8],
        hash_size: i64,
        created_date: f64,
        initial_run: Option<&TracePathRunDto>,
    ) -> Result<SavedTracePathDto, StorageError> {
        let id = new_uuid_v4()?;
        self.create_saved_trace_path_with_id(
            id,
            radio_id,
            name,
            path_bytes,
            hash_size,
            created_date,
            initial_run,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn create_saved_trace_path_with_id(
        &self,
        id: UuidBytes,
        radio_id: UuidBytes,
        name: &str,
        path_bytes: &[u8],
        hash_size: i64,
        created_date: f64,
        initial_run: Option<&TracePathRunDto>,
    ) -> Result<SavedTracePathDto, StorageError> {
        check_finite(created_date, "created_date")?;
        self.with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO saved_trace_paths (id, radio_id, name, path_bytes, hash_size, created_date)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6);",
                params![&id[..], &radio_id[..], name, path_bytes, hash_size, created_date],
            )?;
            let mut runs = Vec::new();
            if let Some(run) = initial_run {
                insert_trace_run_tx(tx, &id, run)?;
                runs.push(run.clone());
            }
            Ok(SavedTracePathDto {
                id,
                radio_id,
                name: name.to_owned(),
                path_bytes: path_bytes.to_vec(),
                hash_size,
                created_date,
                runs,
            })
        })
    }

    pub fn update_saved_trace_path_name(
        &self,
        id: UuidBytes,
        name: &str,
    ) -> Result<(), StorageError> {
        self.exec_write_checked(
            "UPDATE saved_trace_paths SET name = ?2 WHERE id = ?1;",
            params![&id[..], name],
            StorageError::InvalidData("saved trace path not found"),
        )
    }

    pub fn delete_saved_trace_path(&self, id: UuidBytes) -> Result<(), StorageError> {
        let _ = self.exec_write("DELETE FROM saved_trace_paths WHERE id = ?1;", [&id[..]])?;
        Ok(())
    }

    pub fn append_trace_path_run(
        &self,
        path_id: UuidBytes,
        run: &TracePathRunDto,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            if !query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM saved_trace_paths WHERE id = ?1);",
                [&path_id[..]],
            )? {
                return Err(StorageError::InvalidData("saved trace path not found"));
            }
            insert_trace_run_tx(tx, &path_id, run)
        })
    }
}

pub const SNAPSHOT_MIN_INTERVAL_SECS: f64 = 15.0 * 60.0;
pub(crate) const TELEMETRY_BATTERY_SCAN_LIMIT: i64 = 128;
const SELF_TELEMETRY_CHANNEL: i64 = 1;
const MILLIVOLTS_PER_VOLT: f64 = 1000.0;

pub(crate) fn telemetry_battery_millivolts(
    entries: Option<&[TelemetrySnapshotEntryDto]>,
) -> Option<u16> {
    let entry = entries?
        .iter()
        .find(|e| e.channel == SELF_TELEMETRY_CHANNEL && e.entry_type == "Voltage")?;
    let mv = (entry.value * MILLIVOLTS_PER_VOLT).round();
    if !mv.is_finite() || mv < 0.0 || mv > f64::from(u16::MAX) {
        return None;
    }
    Some(mv as u16)
}

macro_rules! snapshot_select_cols {
    () => {
        "id, timestamp, node_public_key, self_radio_id, battery_millivolts, last_snr, last_rssi, noise_floor, uptime_seconds, rx_airtime_seconds, packets_sent, packets_received, receive_errors, sent_direct, sent_flood, received_direct, received_flood, direct_duplicates, flood_duplicates, posted_count, post_push_count, neighbor_snapshots_json, telemetry_entries_json, latitude, longitude, altitude"
    };
}
pub(crate) const SNAPSHOT_SELECT_COLS: &str = snapshot_select_cols!();

macro_rules! snapshot_sql {
    ($name:ident, $tail:literal) => {
        pub(crate) const $name: &str = concat!(
            "SELECT ",
            snapshot_select_cols!(),
            " FROM node_status_snapshots ",
            $tail
        );
    };
}

snapshot_sql!(
    SNAPSHOT_LATEST_REMOTE_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id IS NULL ORDER BY timestamp DESC LIMIT 1;"
);
snapshot_sql!(
    SNAPSHOT_LATEST_REMOTE_SINCE_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id IS NULL AND timestamp >= ?2 ORDER BY timestamp DESC LIMIT 1;"
);
snapshot_sql!(
    SNAPSHOT_LATEST_SELF_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id = ?2 ORDER BY timestamp DESC LIMIT 1;"
);
snapshot_sql!(
    SNAPSHOT_LATEST_SELF_SINCE_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id = ?2 AND timestamp >= ?3 ORDER BY timestamp DESC LIMIT 1;"
);
snapshot_sql!(
    SNAPSHOT_BY_PK_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id IS NULL ORDER BY timestamp ASC;"
);
snapshot_sql!(
    SNAPSHOT_BY_PK_SINCE_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id IS NULL AND timestamp >= ?2 ORDER BY timestamp ASC;"
);
snapshot_sql!(
    SNAPSHOT_SELF_BY_PK_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id = ?2 ORDER BY timestamp ASC;"
);
snapshot_sql!(
    SNAPSHOT_LATEST_BATTERY_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id IS NULL AND battery_millivolts IS NOT NULL ORDER BY timestamp DESC LIMIT 1;"
);
snapshot_sql!(SNAPSHOT_BY_ID_SQL, "WHERE id = ?1 LIMIT 1;");
snapshot_sql!(
    SNAPSHOT_PREV_STATUS_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id IS NULL AND timestamp < ?2 AND uptime_seconds IS NOT NULL ORDER BY timestamp DESC LIMIT 1;"
);
snapshot_sql!(
    SNAPSHOT_PREV_NEIGHBOR_SQL,
    "WHERE node_public_key = ?1 AND self_radio_id IS NULL AND timestamp < ?2 AND timestamp >= ?3 AND neighbor_snapshots_json IS NOT NULL ORDER BY timestamp DESC LIMIT 1;"
);
pub(crate) const SNAPSHOT_LATEST_TELEMETRY_CANDIDATES_SQL: &str = "SELECT id, telemetry_entries_json FROM node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS NULL AND telemetry_entries_json IS NOT NULL ORDER BY timestamp DESC LIMIT ?2;";
pub(crate) const SNAPSHOT_LATEST_REMOTE_TS_SQL: &str = "SELECT timestamp FROM node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS NULL AND timestamp <= ?2 ORDER BY timestamp DESC LIMIT 1;";
pub(crate) const SNAPSHOT_OLDER_NEIGHBOR_JSON_SQL: &str = "SELECT neighbor_snapshots_json FROM node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS NULL AND timestamp < ?2 AND timestamp >= ?3 AND neighbor_snapshots_json IS NOT NULL ORDER BY timestamp DESC LIMIT ?4;";

pub(crate) fn map_snapshot_row(row: &Row<'_>) -> Result<NodeStatusSnapshotDto, StorageError> {
    let (nb_json, tel_json): (Option<String>, Option<String>) = (row.get(21)?, row.get(22)?);
    crate::db::row_dto!(row => NodeStatusSnapshotDto {
        id: u 0, timestamp: g 1, node_public_key: g 2, self_radio_id: ou 3,
        battery_millivolts: g 4, last_snr: g 5, last_rssi: g 6, noise_floor: g 7,
        uptime_seconds: g 8, rx_airtime_seconds: g 9, packets_sent: g 10, packets_received: g 11,
        receive_errors: g 12, sent_direct: g 13, sent_flood: g 14, received_direct: g 15,
        received_flood: g 16, direct_duplicates: g 17, flood_duplicates: g 18, posted_count: g 19,
        post_push_count: g 20,
        neighbor_snapshots = nb_json.map(|s| serde_json::from_str(&s)).transpose()?,
        telemetry_entries = tel_json.map(|s| serde_json::from_str(&s)).transpose()?,
        latitude: g 23, longitude: g 24, altitude: g 25,
    })
}

pub(crate) fn latest_snapshot_conn(
    conn: &Connection,
    node_public_key: &[u8],
    self_radio_id: Option<&UuidBytes>,
    since: Option<f64>,
) -> Result<Option<NodeStatusSnapshotDto>, StorageError> {
    match (self_radio_id, since) {
        (None, None) => query_opt(
            conn,
            SNAPSHOT_LATEST_REMOTE_SQL,
            [node_public_key],
            map_snapshot_row,
        ),
        (None, Some(s)) => query_opt(
            conn,
            SNAPSHOT_LATEST_REMOTE_SINCE_SQL,
            params![node_public_key, s],
            map_snapshot_row,
        ),
        (Some(rid), None) => query_opt(
            conn,
            SNAPSHOT_LATEST_SELF_SQL,
            params![node_public_key, &rid[..]],
            map_snapshot_row,
        ),
        (Some(rid), Some(s)) => query_opt(
            conn,
            SNAPSHOT_LATEST_SELF_SINCE_SQL,
            params![node_public_key, &rid[..], s],
            map_snapshot_row,
        ),
    }
}

pub(crate) struct SnapshotInsertParams<'a> {
    pub captured_at: f64,
    pub node_public_key: &'a [u8],
    pub self_radio_id: Option<UuidBytes>,
    pub status: Option<&'a NodeStatusMetrics>,
    pub telemetry: Option<&'a [TelemetrySnapshotEntryDto]>,
    pub neighbors: Option<&'a [NeighborSnapshotEntryDto]>,
    pub location: Option<(f64, f64, Option<f64>)>,
    pub replaces_status: bool,
    pub replaces_telemetry: bool,
}

fn apply_status_metrics(dto: &mut NodeStatusSnapshotDto, status: &NodeStatusMetrics) {
    macro_rules! cp { ($($f:ident),+) => { $(dto.$f = status.$f;)+ }; }
    cp!(
        battery_millivolts,
        last_snr,
        last_rssi,
        noise_floor,
        uptime_seconds,
        rx_airtime_seconds,
        packets_sent,
        packets_received,
        receive_errors,
        sent_direct,
        sent_flood,
        received_direct,
        received_flood,
        direct_duplicates,
        flood_duplicates,
        posted_count,
        post_push_count
    );
}

macro_rules! snapshot_params {
    ($s:expr, $nb:expr, $tel:expr) => {
        params![
            &$s.id[..],
            $s.timestamp,
            &$s.node_public_key,
            $s.self_radio_id.as_ref().map(|b| &b[..]),
            $s.battery_millivolts,
            $s.last_snr,
            $s.last_rssi,
            $s.noise_floor,
            $s.uptime_seconds,
            $s.rx_airtime_seconds,
            $s.packets_sent,
            $s.packets_received,
            $s.receive_errors,
            $s.sent_direct,
            $s.sent_flood,
            $s.received_direct,
            $s.received_flood,
            $s.direct_duplicates,
            $s.flood_duplicates,
            $s.posted_count,
            $s.post_push_count,
            $nb,
            $tel,
            $s.latitude,
            $s.longitude,
            $s.altitude
        ]
    };
}
pub(crate) use snapshot_params;

pub(crate) fn insert_or_enrich_snapshot_tx(
    tx: &Transaction<'_>,
    latest: Option<NodeStatusSnapshotDto>,
    input: SnapshotInsertParams<'_>,
) -> Result<NodeStatusSnapshotDto, StorageError> {
    check_finite(input.captured_at, "captured_at")?;
    if let Some(status) = input.status {
        check_opt_finite(status.last_snr, "last_snr")?;
    }
    for entry in input.telemetry.into_iter().flatten() {
        check_finite(entry.value, "telemetry.value")?;
    }
    for entry in input.neighbors.into_iter().flatten() {
        check_finite(entry.snr, "neighbor.snr")?;
    }
    if let Some((lat, lon, alt)) = input.location {
        check_finite(lat, "latitude")?;
        check_finite(lon, "longitude")?;
        check_opt_finite(alt, "altitude")?;
    }
    let split_for_existing_location =
        input.replaces_telemetry && latest.as_ref().is_some_and(|l| l.latitude.is_some());
    let dto = if let Some(mut cur) = latest
        && !split_for_existing_location
        && (input.captured_at - cur.timestamp) < SNAPSHOT_MIN_INTERVAL_SECS
    {
        if let Some(status) = input.status {
            if input.replaces_status {
                apply_status_metrics(&mut cur, status);
                cur.timestamp = input.captured_at;
            } else if cur.uptime_seconds.is_none() {
                apply_status_metrics(&mut cur, status);
            }
        }
        if let Some(tel) = input.telemetry {
            let keeps_existing_battery = telemetry_battery_millivolts(Some(tel)).is_none()
                && telemetry_battery_millivolts(cur.telemetry_entries.as_deref()).is_some();
            if !keeps_existing_battery {
                cur.telemetry_entries = Some(tel.to_vec());
                if input.replaces_telemetry
                    || (cur.uptime_seconds.is_none() && cur.latitude.is_none())
                {
                    cur.timestamp = input.captured_at;
                }
            }
        }
        if let Some(neighbors) = input.neighbors {
            cur.neighbor_snapshots = Some(neighbors.to_vec());
        }
        if let Some((lat, lon, alt)) = input.location
            && cur.latitude.is_none()
        {
            cur.latitude = Some(lat);
            cur.longitude = Some(lon);
            cur.altitude = alt;
        }
        cur
    } else {
        let mut created = NodeStatusSnapshotDto {
            id: new_uuid_v4()?,
            timestamp: input.captured_at,
            node_public_key: input.node_public_key.to_vec(),
            self_radio_id: input.self_radio_id,
            ..Default::default()
        };
        created.neighbor_snapshots = input.neighbors.map(ToOwned::to_owned);
        created.telemetry_entries = input.telemetry.map(ToOwned::to_owned);
        if let Some((lat, lon, alt)) = input.location {
            created.latitude = Some(lat);
            created.longitude = Some(lon);
            created.altitude = alt;
        }
        if let Some(status) = input.status {
            apply_status_metrics(&mut created, status);
        }
        created
    };

    let nb_json = dto
        .neighbor_snapshots
        .as_ref()
        .map(serde_json::to_string)
        .transpose()?;
    let tel_json = dto
        .telemetry_entries
        .as_ref()
        .map(serde_json::to_string)
        .transpose()?;
    tx.execute(
        "INSERT OR REPLACE INTO node_status_snapshots (id, timestamp, node_public_key, self_radio_id, battery_millivolts, last_snr, last_rssi, noise_floor, uptime_seconds, rx_airtime_seconds, packets_sent, packets_received, receive_errors, sent_direct, sent_flood, received_direct, received_flood, direct_duplicates, flood_duplicates, posted_count, post_push_count, neighbor_snapshots_json, telemetry_entries_json, latitude, longitude, altitude) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,?23,?24,?25,?26);",
        snapshot_params!(dto, nb_json.as_deref(), tel_json.as_deref()),
    )?;
    Ok(dto)
}

pub const SNAPSHOT_RETENTION_SECS: f64 = 31_536_000.0;
const NEIGHBOR_BASELINE_HISTORY_LIMIT: i64 = 512;

fn baseline_cutoff_conn(
    conn: &Connection,
    node_public_key: &[u8],
    now_secs: f64,
) -> Result<f64, StorageError> {
    let latest_ts: Option<f64> = conn
        .query_row(
            SNAPSHOT_LATEST_REMOTE_TS_SQL,
            params![node_public_key, now_secs],
            |r| r.get(0),
        )
        .optional()?;
    Ok(match latest_ts {
        Some(ts) if ts <= now_secs && now_secs - ts < SNAPSHOT_MIN_INTERVAL_SECS => ts,
        _ => now_secs,
    })
}

impl SqliteStore {
    pub fn fetch_latest_node_status_snapshot(
        &self,
        node_public_key: &[u8],
    ) -> Result<Option<NodeStatusSnapshotDto>, StorageError> {
        self.with_read(|conn| latest_snapshot_conn(conn, node_public_key, None, None))
    }

    pub fn fetch_previous_status_snapshot(
        &self,
        node_public_key: &[u8],
        before_secs: f64,
    ) -> Result<Option<NodeStatusSnapshotDto>, StorageError> {
        check_finite(before_secs, "before_secs")?;
        self.with_read(|conn| {
            query_opt(
                conn,
                SNAPSHOT_PREV_STATUS_SQL,
                params![node_public_key, before_secs],
                map_snapshot_row,
            )
        })
    }

    pub fn fetch_status_baseline(
        &self,
        node_public_key: &[u8],
        now_secs: f64,
    ) -> Result<Option<NodeStatusSnapshotDto>, StorageError> {
        check_finite(now_secs, "now_secs")?;
        self.with_read_tx(|tx| {
            let cutoff = baseline_cutoff_conn(tx, node_public_key, now_secs)?;
            query_opt(
                tx,
                SNAPSHOT_PREV_STATUS_SQL,
                params![node_public_key, cutoff],
                map_snapshot_row,
            )
        })
    }

    pub fn fetch_neighbor_baseline(
        &self,
        node_public_key: &[u8],
        now_secs: f64,
    ) -> Result<(Option<NodeStatusSnapshotDto>, BTreeSet<Vec<u8>>), StorageError> {
        check_finite(now_secs, "now_secs")?;
        let retention_floor = now_secs - SNAPSHOT_RETENTION_SECS;
        self.with_read_tx(|tx| {
            let cutoff = baseline_cutoff_conn(tx, node_public_key, now_secs)?;
            let Some(previous) = query_opt(
                tx,
                SNAPSHOT_PREV_NEIGHBOR_SQL,
                params![node_public_key, cutoff, retention_floor],
                map_snapshot_row,
            )?
            else {
                return Ok((None, BTreeSet::new()));
            };
            let mut seen_prefixes: BTreeSet<Vec<u8>> = previous
                .neighbor_snapshots
                .iter()
                .flatten()
                .map(|e| e.public_key_prefix.clone())
                .collect();
            for json in query_all(
                tx,
                SNAPSHOT_OLDER_NEIGHBOR_JSON_SQL,
                params![
                    node_public_key,
                    previous.timestamp,
                    retention_floor,
                    NEIGHBOR_BASELINE_HISTORY_LIMIT
                ],
                |r| Ok(r.get::<_, String>(0)?),
            )? {
                let entries: Vec<NeighborSnapshotEntryDto> = serde_json::from_str(&json)?;
                seen_prefixes.extend(entries.into_iter().map(|e| e.public_key_prefix));
            }
            Ok((Some(previous), seen_prefixes))
        })
    }

    pub fn fetch_node_status_snapshots(
        &self,
        node_public_key: &[u8],
        since: Option<f64>,
    ) -> Result<Vec<NodeStatusSnapshotDto>, StorageError> {
        check_opt_finite(since, "since")?;
        self.with_read(|conn| match since {
            Some(cutoff) => query_all(
                conn,
                SNAPSHOT_BY_PK_SINCE_SQL,
                params![node_public_key, cutoff],
                map_snapshot_row,
            ),
            None => query_all(
                conn,
                SNAPSHOT_BY_PK_SQL,
                [node_public_key],
                map_snapshot_row,
            ),
        })
    }

    pub fn fetch_self_telemetry_snapshots(
        &self,
        radio_id: UuidBytes,
        node_public_key: &[u8],
    ) -> Result<Vec<NodeStatusSnapshotDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                SNAPSHOT_SELF_BY_PK_SQL,
                params![node_public_key, &radio_id[..]],
                map_snapshot_row,
            )
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn record_node_status_snapshot(
        &self,
        node_public_key: &[u8],
        status: Option<&NodeStatusMetrics>,
        telemetry: Option<&[TelemetrySnapshotEntryDto]>,
        neighbors: Option<&[NeighborSnapshotEntryDto]>,
        location: Option<(f64, f64, Option<f64>)>,
        captured_at: f64,
    ) -> Result<UuidBytes, StorageError> {
        check_finite(captured_at, "captured_at")?;
        self.with_write_tx(|tx| {
            let latest = latest_snapshot_conn(
                tx,
                node_public_key,
                None,
                Some(captured_at - SNAPSHOT_MIN_INTERVAL_SECS),
            )?;
            let dto = insert_or_enrich_snapshot_tx(
                tx,
                latest,
                SnapshotInsertParams {
                    captured_at,
                    node_public_key,
                    self_radio_id: None,
                    status,
                    telemetry,
                    neighbors,
                    location,
                    replaces_status: false,
                    replaces_telemetry: false,
                },
            )?;
            Ok(dto.id)
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn record_self_telemetry_snapshot(
        &self,
        device_id: UuidBytes,
        radio_id: UuidBytes,
        node_public_key: &[u8],
        telemetry: Option<&[TelemetrySnapshotEntryDto]>,
        location: Option<(f64, f64, Option<f64>)>,
        captured_at: f64,
    ) -> Result<Option<UuidBytes>, StorageError> {
        check_finite(captured_at, "captured_at")?;
        self.with_write_tx(|tx| {
            let device_match: Option<(UuidBytes, Vec<u8>)> = tx
                .query_row(
                    "SELECT radio_id, public_key FROM radios WHERE device_id = ?1;",
                    [&device_id[..]],
                    |r| Ok((blob_uuid(r, 0)?, r.get(1)?)),
                )
                .optional()?;
            let Some((stored_radio_id, stored_pk)) = device_match else {
                return Ok(None);
            };
            if stored_radio_id != radio_id || stored_pk.as_slice() != node_public_key {
                return Ok(None);
            }

            let latest = latest_snapshot_conn(
                tx,
                node_public_key,
                Some(&radio_id),
                Some(captured_at - SNAPSHOT_MIN_INTERVAL_SECS),
            )?;
            let adds_first_fix =
                location.is_some() && latest.as_ref().is_none_or(|l| l.latitude.is_none());
            let dto = insert_or_enrich_snapshot_tx(
                tx,
                if adds_first_fix { None } else { latest },
                SnapshotInsertParams {
                    captured_at,
                    node_public_key,
                    self_radio_id: Some(radio_id),
                    status: None,
                    telemetry,
                    neighbors: None,
                    location,
                    replaces_status: false,
                    replaces_telemetry: false,
                },
            )?;
            Ok(Some(dto.id))
        })
    }

    pub fn delete_old_node_status_snapshots(&self, older_than: f64) -> Result<usize, StorageError> {
        check_finite(older_than, "older_than")?;
        self.exec_write(
            "DELETE FROM node_status_snapshots WHERE timestamp < ?1;",
            [older_than],
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::db::StoragePaths;
    use tempfile::TempDir;

    fn make_rx_row(
        id_byte: u8,
        radio_id: UuidBytes,
        received_at: f64,
        snr: Option<f64>,
    ) -> RxLogEntryDto {
        RxLogEntryDto {
            id: [id_byte; 16],
            radio_id,
            received_at,
            snr,
            rssi: Some(-80),
            route_type: 1,
            payload_type: 2,
            payload_version: 0,
            transport_code: None,
            path_length: 1,
            path_nodes: vec![0xAA],
            packet_payload: vec![1, 2, 3],
            raw_payload: vec![1, 2, 3, 4],
            packet_hash: format!("hash-{id_byte}"),
            channel_index: None,
            channel_name: None,
            decrypt_status: 0,
            from_contact_name: None,
            to_contact_name: None,
            sender_timestamp: Some(1_700_000_000),
            region_scope: None,
            region_scope_matches: Vec::new(),
            payload_type_bits: 2,
            decoded_text: None,
            datagram_data_type: None,
            datagram_data: None,
            summary: Default::default(),
        }
    }

    #[test]
    fn save_rx_log_entry_rejects_non_finite_and_persists_directly() {
        let tmp = TempDir::new().unwrap();
        let store = SqliteStore::open(StoragePaths::with_single_dir(tmp.path())).unwrap();
        let rid = [0x22; 16];
        store
            .with_write_tx(|tx| {
                tx.execute(
                    "INSERT INTO radios (device_id, radio_id, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude, ble_pin, manual_add_contacts, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected, last_contact_sync, is_active) VALUES (?1,?2,?3,'R',10,'1.0','M','2026',100,8,915000,250000,10,5,20,20,0.0,0.0,0,0,2,2,0,0,0,1.0,0,1);",
                    params![&[0x21u8; 16][..], &rid[..], &[0x23u8; 32][..]],
                )?;
                Ok(())
            })
            .unwrap();

        assert!(matches!(
            store.save_rx_log_entry(make_rx_row(1, rid, f64::NAN, Some(5.0))),
            Err(StorageError::NonFiniteFloat {
                field: "received_at"
            })
        ));
        assert!(matches!(
            store.save_rx_log_entry(make_rx_row(2, rid, 100.0, Some(f64::INFINITY))),
            Err(StorageError::NonFiniteFloat { field: "snr" })
        ));
        store
            .save_rx_log_entry(make_rx_row(3, rid, 101.0, Some(6.5)))
            .unwrap();

        let rows = store.fetch_rx_log_entries(rid, 10).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].id[0], 3);
        assert_eq!(rows[0].snr, Some(6.5));
    }
}
