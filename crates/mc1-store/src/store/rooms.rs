use crate::backup::dto::{
    BroadcastDeliveryStatus, NOTIFICATION_LEVEL_ALL, RemoteNodeSessionDto, RoomMessageDto,
    RoomMessageStatus,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{
    SqliteStore, blob_prefix_upper_bound, query_all, query_exists, query_opt, sql_placeholders,
};
use crate::error::StorageError;
use crate::store::{
    CHUNK_BIND_LIMIT, blob_uuid, check_finite, check_opt_finite, clamp_sql_limit,
    messages::compute_text_searchable_override, next_admitted_seq_tx,
};
use mc1_codecs::media::has_inline_media_text;
use meshcore::TextType;
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params, types::Value};
use std::collections::BTreeSet;

pub const REMOTE_NODE_ROLE_REPEATER: u8 = 2;
pub const REMOTE_NODE_ROLE_ROOM_SERVER: u8 = 3;
pub const REMOTE_NODE_ROLE_SENSOR: u8 = 4;

pub const ROOM_PERMISSION_GUEST: u8 = 0;
pub const ROOM_PERMISSION_READ_WRITE: u8 = 1;
pub const ROOM_PERMISSION_ADMIN: u8 = 2;

#[derive(Debug, Clone, PartialEq)]
pub struct RoomSessionPresentation {
    pub radio_id: UuidBytes,
    pub public_key: Vec<u8>,
    pub name: String,
    pub role: u8,
    pub latitude: f64,
    pub longitude: f64,
}

macro_rules! session_select_cols {
    () => {
        "id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count, notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp, last_message_date, last_read_watermark, has_unread_reminder"
    };
}
pub(crate) const SESSION_SELECT_COLS: &str = session_select_cols!();
pub(crate) const SESSION_STAGE_COLS: &str = "id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count, notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp, last_message_date";

const SESSION_BY_RADIO_ORDERED_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    " FROM remote_node_sessions WHERE radio_id = ?1 ORDER BY name ASC;"
);
const SESSION_BY_PK_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    " FROM remote_node_sessions WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;"
);
const SESSION_BY_PREFIX_BOUNDED_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    " FROM remote_node_sessions WHERE radio_id = ?1 AND public_key >= ?2 AND public_key < ?3 ORDER BY public_key ASC;"
);
const SESSION_BY_PREFIX_UNBOUNDED_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    " FROM remote_node_sessions WHERE radio_id = ?1 AND public_key >= ?2 ORDER BY public_key ASC;"
);
const SESSION_BY_ID_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    " FROM remote_node_sessions WHERE id = ?1 LIMIT 1;"
);

macro_rules! session_params {
    ($s:expr, $role:expr, $perm:expr, $unread:expr, $notif:expr) => {
        params![
            &$s.id[..],
            &$s.radio_id[..],
            &$s.public_key,
            &$s.name,
            $role,
            $s.latitude,
            $s.longitude,
            $perm,
            $s.last_connected_date,
            $s.last_battery_millivolts,
            $s.last_uptime_seconds,
            $s.last_noise_floor,
            $unread,
            $notif,
            $s.is_pinned,
            $s.last_rx_airtime_seconds,
            $s.neighbor_count,
            $s.last_sync_timestamp,
            $s.last_message_date,
        ]
    };
}
pub(crate) use session_params;

pub(crate) fn map_session_row(row: &Row<'_>) -> Result<RemoteNodeSessionDto, StorageError> {
    crate::db::row_dto!(row => RemoteNodeSessionDto {
        id: u 0, radio_id: u 1, public_key: g 2, name: g 3, role: g 4, latitude: g 5,
        longitude: g 6, permission_level: g 7, last_connected_date: g 8,
        last_battery_millivolts: g 9, last_uptime_seconds: g 10, last_noise_floor: g 11,
        unread_count: g 12, notification_level: g 13, is_pinned: g 14,
        last_rx_airtime_seconds: g 15, neighbor_count: g 16,
        last_sync_timestamp: g 17, last_message_date: g 18,
        last_read_watermark: g 19, has_unread_reminder: g 20,
    })
}

fn mark_room_read_tx(tx: &Transaction<'_>, session_id: &UuidBytes) -> Result<usize, StorageError> {
    let max_seq: Option<i64> = tx.query_row(
        "SELECT MAX(admitted_seq) FROM room_messages WHERE session_id = ?1;",
        [&session_id[..]],
        |r| r.get(0),
    )?;
    let changed = tx.execute(
        "UPDATE remote_node_sessions
         SET unread_count = 0,
             has_unread_reminder = 0,
             last_read_watermark = CASE
                 WHEN ?2 IS NULL THEN last_read_watermark
                 WHEN last_read_watermark IS NULL THEN ?2
                 ELSE MAX(last_read_watermark, ?2)
             END
         WHERE id = ?1;",
        params![&session_id[..], max_seq],
    )?;
    Ok(changed)
}

fn fetch_session_by_id_conn(
    conn: &Connection,
    id: &UuidBytes,
) -> Result<Option<RemoteNodeSessionDto>, StorageError> {
    query_opt(conn, SESSION_BY_ID_SQL, [&id[..]], map_session_row)
}

impl SqliteStore {
    pub fn fetch_remote_node_session_by_id(
        &self,
        id: UuidBytes,
    ) -> Result<Option<RemoteNodeSessionDto>, StorageError> {
        self.with_read(|conn| fetch_session_by_id_conn(conn, &id))
    }

    pub fn fetch_remote_node_sessions(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<RemoteNodeSessionDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                SESSION_BY_RADIO_ORDERED_SQL,
                [&radio_id[..]],
                map_session_row,
            )
        })
    }

    pub fn fetch_remote_node_session_by_public_key(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
    ) -> Result<Option<RemoteNodeSessionDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                SESSION_BY_PK_SQL,
                params![&radio_id[..], public_key],
                map_session_row,
            )
        })
    }

    pub fn fetch_remote_node_session_by_prefix(
        &self,
        radio_id: UuidBytes,
        prefix: &[u8],
    ) -> Result<Option<RemoteNodeSessionDto>, StorageError> {
        if prefix.is_empty() {
            return Ok(None);
        }
        let upper = blob_prefix_upper_bound(prefix);
        self.with_read(|conn| {
            let candidates = match upper {
                Some(ref hi) => query_all(
                    conn,
                    SESSION_BY_PREFIX_BOUNDED_SQL,
                    params![&radio_id[..], prefix, hi.as_slice()],
                    map_session_row,
                )?,
                None => query_all(
                    conn,
                    SESSION_BY_PREFIX_UNBOUNDED_SQL,
                    params![&radio_id[..], prefix],
                    map_session_row,
                )?,
            };
            Ok(candidates
                .into_iter()
                .find(|s| s.public_key.starts_with(prefix)))
        })
    }

    pub fn fetch_remote_node_sessions_by_ids(
        &self,
        radio_id: UuidBytes,
        ids: &[UuidBytes],
    ) -> Result<Vec<RemoteNodeSessionDto>, StorageError> {
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        self.with_read(|conn| {
            let mut out = Vec::new();
            for chunk in ids.chunks(crate::store::CHUNK_BIND_LIMIT) {
                let sql = format!(
                    "SELECT {} FROM remote_node_sessions WHERE radio_id = ?1 AND id IN ({}) ORDER BY name ASC;",
                    SESSION_SELECT_COLS,
                    crate::db::sql_placeholders(chunk.len(), 2),
                );
                let mut values = Vec::with_capacity(1 + chunk.len());
                values.push(rusqlite::types::Value::Blob(radio_id.to_vec()));
                values.extend(
                    chunk
                        .iter()
                        .map(|id| rusqlite::types::Value::Blob(id.to_vec())),
                );
                out.extend(query_all(
                    conn,
                    &sql,
                    rusqlite::params_from_iter(values),
                    map_session_row,
                )?);
            }
            out.sort_by(|a, b| a.name.cmp(&b.name));
            Ok(out)
        })
    }

    pub fn fetch_room_session_for_radio_by_prefix(
        &self,
        radio_id: UuidBytes,
        prefix: &[u8],
    ) -> Result<Option<RemoteNodeSessionDto>, StorageError> {
        if prefix.is_empty() {
            return Ok(None);
        }
        let upper = blob_prefix_upper_bound(prefix);
        self.with_read(|conn| {
            let candidates = if let Some(ref hi) = upper {
                let sql = concat!(
                    "SELECT ",
                    session_select_cols!(),
                    " FROM remote_node_sessions WHERE radio_id = ?1 AND public_key >= ?2 AND public_key < ?3 AND role_raw_value = ?4 ORDER BY public_key ASC;"
                );
                query_all(
                    conn,
                    sql,
                    params![&radio_id[..], prefix, hi.as_slice(), REMOTE_NODE_ROLE_ROOM_SERVER],
                    map_session_row,
                )?
            } else {
                let sql = concat!(
                    "SELECT ",
                    session_select_cols!(),
                    " FROM remote_node_sessions WHERE radio_id = ?1 AND public_key >= ?2 AND role_raw_value = ?3 ORDER BY public_key ASC;"
                );
                query_all(
                    conn,
                    sql,
                    params![&radio_id[..], prefix, REMOTE_NODE_ROLE_ROOM_SERVER],
                    map_session_row,
                )?
            };
            Ok(candidates
                .into_iter()
                .find(|dto| dto.public_key.starts_with(prefix)))
        })
    }

    pub fn reuse_or_create_remote_node_session(
        &self,
        presentation: &RoomSessionPresentation,
    ) -> Result<RemoteNodeSessionDto, StorageError> {
        check_finite(presentation.latitude, "latitude")?;
        check_finite(presentation.longitude, "longitude")?;
        self.with_write_tx(|tx| {
            let new_id = new_uuid_v4()?;
            let session_id: UuidBytes = tx.query_row(
                "INSERT INTO remote_node_sessions (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count, notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp, last_message_date)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,NULL,NULL,NULL,NULL,0,?9,0,NULL,0,0,NULL)
                 ON CONFLICT(radio_id, public_key) DO UPDATE SET
                     name = excluded.name,
                     role_raw_value = excluded.role_raw_value,
                     latitude = excluded.latitude,
                     longitude = excluded.longitude
                 RETURNING id;",
                params![
                    &new_id[..],
                    &presentation.radio_id[..],
                    &presentation.public_key,
                    &presentation.name,
                    presentation.role,
                    presentation.latitude,
                    presentation.longitude,
                    ROOM_PERMISSION_GUEST,
                    NOTIFICATION_LEVEL_ALL,
                ],
                |r| blob_uuid(r, 0),
            )?;
            fetch_session_by_id_conn(tx, &session_id)?
                .ok_or(StorageError::RemoteNodeSessionNotFound)
        })
    }

    pub fn update_remote_node_session_login(
        &self,
        id: UuidBytes,
        permission_level: u8,
        connected_at: Option<f64>,
    ) -> Result<(), StorageError> {
        check_opt_finite(connected_at, "connected_at")?;
        let _ = self.exec_write(
            "UPDATE remote_node_sessions SET permission_level_raw_value = ?2, last_connected_date = COALESCE(?3, last_connected_date) WHERE id = ?1;",
            params![&id[..], permission_level, connected_at],
        )?;
        Ok(())
    }

    pub fn update_room_activity(
        &self,
        session_id: UuidBytes,
        sync_timestamp: Option<u32>,
        now_epoch_secs: f64,
    ) -> Result<(), StorageError> {
        check_finite(now_epoch_secs, "now_epoch_secs")?;
        self.with_write_tx(|tx| {
            let current_sync: Option<u32> = tx
                .query_row(
                    "SELECT last_sync_timestamp FROM remote_node_sessions WHERE id = ?1 LIMIT 1;",
                    [&session_id[..]],
                    |r| r.get(0),
                )
                .optional()?;
            let Some(prev_sync) = current_sync else {
                return Ok(());
            };
            let next_sync = sync_timestamp.map_or(prev_sync, |ts| prev_sync.max(ts));
            tx.execute(
                "UPDATE remote_node_sessions
                 SET last_sync_timestamp = ?2,
                     last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?3 THEN ?3 ELSE last_message_date END
                 WHERE id = ?1;",
                params![&session_id[..], next_sync, now_epoch_secs],
            )?;
            Ok(())
        })
    }

    pub fn reset_room_unread_count(&self, session_id: UuidBytes) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            mark_room_read_tx(tx, &session_id)?;
            Ok(())
        })
    }

    pub fn clear_room_conversation(&self, session_id: UuidBytes) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "DELETE FROM room_messages WHERE session_id = ?1;",
                [&session_id[..]],
            )?;
            tx.execute(
                "UPDATE remote_node_sessions
                 SET unread_count = 0,
                     last_read_watermark = NULL,
                     has_unread_reminder = 0,
                     last_message_date = NULL
                 WHERE id = ?1;",
                [&session_id[..]],
            )?;
            Ok(())
        })
    }

    pub fn set_session_notification_level(
        &self,
        session_id: UuidBytes,
        level: u8,
    ) -> Result<(), StorageError> {
        if level > NOTIFICATION_LEVEL_ALL {
            return Err(StorageError::InvalidData("invalid notification level"));
        }
        self.exec_write_checked(
            "UPDATE remote_node_sessions SET notification_level = ?2 WHERE id = ?1;",
            params![&session_id[..], level],
            StorageError::RemoteNodeSessionNotFound,
        )
    }

    pub fn set_session_pinned(
        &self,
        session_id: UuidBytes,
        is_pinned: bool,
    ) -> Result<(), StorageError> {
        self.exec_write_checked(
            "UPDATE remote_node_sessions SET is_pinned = ?2 WHERE id = ?1;",
            params![&session_id[..], is_pinned],
            StorageError::RemoteNodeSessionNotFound,
        )
    }

    pub fn delete_remote_node_session(
        &self,
        id: UuidBytes,
    ) -> Result<Option<Vec<u8>>, StorageError> {
        self.with_write_tx(|tx| {
            let meta = query_opt(
                tx,
                "SELECT radio_id, public_key FROM remote_node_sessions WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| Ok((blob_uuid(r, 0)?, r.get::<_, Vec<u8>>(1)?)),
            )?;
            if let Some((radio_id, public_key)) = meta {
                tx.execute(
                    "DELETE FROM recently_blocked_messages WHERE radio_id = ?1 AND conversation_id = ?2;",
                    params![&radio_id[..], &id[..]],
                )?;
                tx.execute("DELETE FROM remote_node_sessions WHERE id = ?1;", [&id[..]])?;
                if !public_key.is_empty()
                    && !query_exists(
                        tx,
                        "SELECT EXISTS(SELECT 1 FROM remote_node_sessions WHERE public_key = ?1);",
                        [public_key.as_slice()],
                    )?
                {
                    return Ok(Some(public_key));
                }
            }
            Ok(None)
        })
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct RoomPostAdmission {
    pub saved: Option<RoomMessageDto>,
    pub recorded_blocked: bool,
}

fn unique_room_author_name_tx(
    conn: &Connection,
    radio_id: UuidBytes,
    prefix: &[u8],
) -> Result<Option<String>, StorageError> {
    if prefix.is_empty() {
        return Ok(None);
    }
    let names = if let Some(hi) = blob_prefix_upper_bound(prefix) {
        query_all(
            conn,
            "SELECT COALESCE(NULLIF(TRIM(nickname), ''), name)
             FROM contacts
             WHERE radio_id = ?1 AND public_key >= ?2 AND public_key < ?3
             LIMIT 2;",
            params![&radio_id[..], prefix, hi.as_slice()],
            |r| Ok(r.get::<_, String>(0)?),
        )?
    } else {
        query_all(
            conn,
            "SELECT COALESCE(NULLIF(TRIM(nickname), ''), name)
             FROM contacts
             WHERE radio_id = ?1 AND public_key >= ?2
             LIMIT 2;",
            params![&radio_id[..], prefix],
            |r| Ok(r.get::<_, String>(0)?),
        )?
    };
    Ok((names.len() == 1)
        .then(|| names.into_iter().next())
        .flatten())
}

macro_rules! room_message_select_cols {
    () => {
        "admitted_seq, id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen, has_inline_media"
    };
}
pub(crate) const ROOM_MESSAGE_INSERT_COLS: &str =
    concat!(room_message_select_cols!(), ", searchable_text_override");
pub(crate) const ROOM_MESSAGE_STAGE_COLS: &str = "id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen, has_inline_media, searchable_text_override";

const ROOM_MESSAGE_BY_ID_SQL: &str = concat!(
    "SELECT ",
    room_message_select_cols!(),
    " FROM room_messages WHERE id = ?1 LIMIT 1;"
);
const ROOM_MESSAGES_PAGED_SQL: &str = concat!(
    "SELECT ",
    room_message_select_cols!(),
    " FROM room_messages WHERE session_id = ?1 ORDER BY timestamp ASC, created_at ASC LIMIT COALESCE(?2, -1) OFFSET COALESCE(?3, 0);"
);
pub(crate) const ROOM_MESSAGE_REPLAY_SQL: &str = "SELECT timestamp, author_key_prefix, text FROM room_messages WHERE session_id = ?1 AND deduplication_key = ?2;";

pub(crate) fn map_room_message_row(row: &Row<'_>) -> Result<RoomMessageDto, StorageError> {
    let is_from_self: bool = row.get(8)?;
    let status_raw: String = row.get(10)?;
    let status = RoomMessageStatus::from_sql(is_from_self, &status_raw)?;
    crate::db::row_dto!(row => RoomMessageDto {
        admitted_seq: g 0, id: u 1, session_id: u 2, author_key_prefix: g 3, author_name: g 4,
        text: g 5, timestamp: g 6, created_at: g 7, is_from_self = is_from_self,
        deduplication_key: g 9, status = status, ack_code: g 11, round_trip_time: g 12,
        retry_attempt: g 13, max_retry_attempts: g 14, failure_seen: g 15, has_inline_media: g 16,
    })
}

macro_rules! room_message_stage_params {
    ($m:expr, $has_inline_media:expr, $searchable_override:expr) => {
        params![
            &$m.id[..],
            &$m.session_id[..],
            &$m.author_key_prefix,
            $m.author_name.as_deref(),
            &$m.text,
            $m.timestamp,
            $m.created_at,
            $m.is_from_self,
            &$m.deduplication_key,
            $m.status.as_sql_str(),
            $m.ack_code,
            $m.round_trip_time,
            $m.retry_attempt,
            $m.max_retry_attempts,
            $m.failure_seen,
            $has_inline_media,
            $searchable_override,
        ]
    };
}
pub(crate) use room_message_stage_params;

fn insert_room_message_tx(tx: &Transaction<'_>, dto: &RoomMessageDto) -> Result<i64, StorageError> {
    check_finite(dto.created_at, "created_at")?;
    if !dto.status.matches_context(dto.is_from_self) {
        return Err(StorageError::InvalidData(
            "room message status does not match is_from_self",
        ));
    }
    let admitted_seq = next_admitted_seq_tx(tx)?;
    let has_inline_media = has_inline_media_text(&dto.text);
    let searchable_override = compute_text_searchable_override(&dto.text);
    tx.execute(
        "INSERT INTO room_messages (admitted_seq, id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen, has_inline_media, searchable_text_override) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18);",
        params![
            admitted_seq,
            &dto.id[..],
            &dto.session_id[..],
            &dto.author_key_prefix,
            dto.author_name.as_deref(),
            &dto.text,
            dto.timestamp,
            dto.created_at,
            dto.is_from_self,
            &dto.deduplication_key,
            dto.status.as_sql_str(),
            dto.ack_code,
            dto.round_trip_time,
            dto.retry_attempt,
            dto.max_retry_attempts,
            dto.failure_seen,
            has_inline_media,
            searchable_override.as_deref(),
        ],
    )?;
    Ok(admitted_seq)
}

fn find_room_author_name_conn(
    conn: &Connection,
    radio_id: UuidBytes,
    prefix: &[u8],
) -> Result<Option<String>, StorageError> {
    if prefix.is_empty() {
        return Ok(None);
    }
    if let Some(hi) = blob_prefix_upper_bound(prefix) {
        query_opt(
            conn,
            "SELECT COALESCE(NULLIF(TRIM(nickname), ''), name)
             FROM contacts
             WHERE radio_id = ?1 AND public_key >= ?2 AND public_key < ?3
             ORDER BY last_heard_timestamp DESC, id ASC
             LIMIT 1;",
            params![&radio_id[..], prefix, hi.as_slice()],
            |r| Ok(r.get::<_, String>(0)?),
        )
    } else {
        query_opt(
            conn,
            "SELECT COALESCE(NULLIF(TRIM(nickname), ''), name)
             FROM contacts
             WHERE radio_id = ?1 AND public_key >= ?2
             ORDER BY last_heard_timestamp DESC, id ASC
             LIMIT 1;",
            params![&radio_id[..], prefix],
            |r| Ok(r.get::<_, String>(0)?),
        )
    }
}

fn has_exact_room_replay_tx(
    tx: &Transaction<'_>,
    post: &RoomMessageDto,
) -> Result<bool, StorageError> {
    let mut stmt = tx.prepare(ROOM_MESSAGE_REPLAY_SQL)?;
    let mut rows = stmt.query(params![&post.session_id[..], &post.deduplication_key])?;
    while let Some(r) = rows.next()? {
        let ts: u32 = r.get(0)?;
        let prefix: Vec<u8> = r.get(1)?;
        let text: String = r.get(2)?;
        if ts == post.timestamp
            && prefix == post.author_key_prefix
            && text.as_bytes() == post.text.as_bytes()
        {
            return Ok(true);
        }
    }
    Ok(false)
}

fn query_room_messages_paged(
    conn: &Connection,
    session_id: UuidBytes,
    limit: Option<usize>,
    offset: Option<usize>,
) -> Result<Vec<RoomMessageDto>, StorageError> {
    query_all(
        conn,
        ROOM_MESSAGES_PAGED_SQL,
        params![
            &session_id[..],
            limit.map(clamp_sql_limit),
            offset.map(clamp_sql_limit),
        ],
        map_room_message_row,
    )
}

fn has_room_session_conn(
    conn: &Connection,
    radio_id: UuidBytes,
    session_id: UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM remote_node_sessions WHERE id = ?1 AND radio_id = ?2 AND role_raw_value = ?3);",
        params![&session_id[..], &radio_id[..], REMOTE_NODE_ROLE_ROOM_SERVER],
    )
}

fn has_recently_blocked_room_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
    conversation_id: Option<UuidBytes>,
    post: &RoomMessageDto,
) -> Result<bool, StorageError> {
    crate::store::text_rules::has_recently_blocked_tx(
        tx,
        radio_id,
        conversation_id,
        Some(&post.author_key_prefix),
        post.timestamp,
        Some(TextType::Signed as u8),
        post.text.as_bytes(),
    )
}

impl SqliteStore {
    pub fn insert_outgoing_room_message(&self, dto: &RoomMessageDto) -> Result<bool, StorageError> {
        check_finite(dto.created_at, "created_at")?;
        if !dto.is_from_self || !matches!(dto.status, RoomMessageStatus::Outgoing(_)) {
            return Err(StorageError::InvalidData(
                "outgoing room message requires is_from_self and outgoing status",
            ));
        }
        self.with_write_tx(|tx| {
            if query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM room_messages WHERE id = ?1);",
                [&dto.id[..]],
            )? {
                return Ok(false);
            }
            insert_room_message_tx(tx, dto)?;
            Ok(true)
        })
    }

    pub fn update_room_message_wire_timestamp(
        &self,
        id: UuidBytes,
        timestamp: u32,
        deduplication_key: &str,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE room_messages SET timestamp = ?2, created_at = ?3, deduplication_key = ?4 WHERE id = ?1;",
            params![&id[..], timestamp, f64::from(timestamp), deduplication_key],
        )?;
        Ok(())
    }

    pub fn fetch_room_message(
        &self,
        id: UuidBytes,
    ) -> Result<Option<RoomMessageDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                ROOM_MESSAGE_BY_ID_SQL,
                [&id[..]],
                map_room_message_row,
            )
        })
    }

    pub fn fetch_room_max_wire_timestamp(
        &self,
        radio_id: UuidBytes,
        room_pub_key: &[u8],
    ) -> Result<Option<u32>, StorageError> {
        self.with_read(|conn| {
            let max_ts: Option<u32> = conn.query_row(
                "SELECT MAX(rm.timestamp)
                 FROM room_messages rm
                 INNER JOIN remote_node_sessions s ON s.id = rm.session_id
                 WHERE s.radio_id = ?1
                   AND s.public_key = ?2
                   AND rm.is_from_self != 0;",
                params![&radio_id[..], room_pub_key],
                |r| r.get(0),
            )?;
            Ok(max_ts)
        })
    }

    pub fn update_room_message_status(
        &self,
        id: UuidBytes,
        status: BroadcastDeliveryStatus,
        ack_code: Option<u32>,
        round_trip_time: Option<u32>,
    ) -> Result<(), StorageError> {
        self.update_room_msg_status_inner(id, status, Some((ack_code, round_trip_time)), None)
    }

    pub fn update_room_message_retry_status(
        &self,
        id: UuidBytes,
        status: BroadcastDeliveryStatus,
        retry_attempt: i64,
        max_retry_attempts: i64,
    ) -> Result<(), StorageError> {
        self.update_room_msg_status_inner(
            id,
            status,
            None,
            Some((retry_attempt, max_retry_attempts)),
        )
    }

    fn update_room_msg_status_inner(
        &self,
        id: UuidBytes,
        status: BroadcastDeliveryStatus,
        ack: Option<(Option<u32>, Option<u32>)>,
        retry: Option<(i64, i64)>,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let Some((is_from_self, prev_status_raw, prev_seen, prev_ack, prev_rtt)) = query_opt(
                tx,
                "SELECT is_from_self, status, failure_seen, ack_code, round_trip_time FROM room_messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| {
                    Ok((
                        r.get::<_, bool>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, bool>(2)?,
                        r.get::<_, Option<u32>>(3)?,
                        r.get::<_, Option<u32>>(4)?,
                    ))
                },
            )?
            else {
                return Ok(());
            };
            if !is_from_self {
                return Err(StorageError::InvalidData(
                    "cannot update delivery status on incoming room message",
                ));
            }
            let prev_status = BroadcastDeliveryStatus::from_sql_str(&prev_status_raw)?;
            if prev_status == BroadcastDeliveryStatus::Sent
                && prev_ack.is_some()
                && status != BroadcastDeliveryStatus::Sent
            {
                return Ok(());
            }
            let next_seen = prev_seen
                && !(status == BroadcastDeliveryStatus::Failed
                    && prev_status != BroadcastDeliveryStatus::Failed);
            if let Some((ack_code, rtt)) = ack {
                tx.execute(
                    "UPDATE room_messages SET status = ?2, failure_seen = ?3, ack_code = ?4, round_trip_time = ?5 WHERE id = ?1;",
                    params![
                        &id[..],
                        status.as_sql_str(),
                        next_seen,
                        ack_code.or(prev_ack),
                        rtt.or(prev_rtt),
                    ],
                )?;
            } else if let Some((attempt, max_attempts)) = retry {
                tx.execute(
                    "UPDATE room_messages SET status = ?2, failure_seen = ?3, retry_attempt = ?4, max_retry_attempts = ?5 WHERE id = ?1;",
                    params![&id[..], status.as_sql_str(), next_seen, attempt, max_attempts],
                )?;
            }
            Ok(())
        })
    }

    pub fn fetch_room_messages_for_radio(
        &self,
        radio_id: UuidBytes,
        session_id: UuidBytes,
        limit: Option<usize>,
        offset: Option<usize>,
    ) -> Result<Vec<RoomMessageDto>, StorageError> {
        self.with_read_tx(|tx| {
            if !has_room_session_conn(tx, radio_id, session_id)? {
                return Ok(Vec::new());
            }
            query_room_messages_paged(tx, session_id, limit, offset)
        })
    }

    pub fn fetch_room_messages_newest_first_for_radio(
        &self,
        radio_id: UuidBytes,
        session_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<RoomMessageDto>, StorageError> {
        self.with_read_tx(|tx| {
            if !has_room_session_conn(tx, radio_id, session_id)? {
                return Ok(Vec::new());
            }
            let sql = concat!(
                "SELECT ",
                room_message_select_cols!(),
                " FROM room_messages WHERE session_id = ?1 ORDER BY timestamp DESC, created_at DESC, id DESC LIMIT ?2;"
            );
            query_all(tx, sql, params![&session_id[..], clamp_sql_limit(limit)], map_room_message_row)
        })
    }

    pub fn fetch_room_messages_before_for_radio(
        &self,
        radio_id: UuidBytes,
        session_id: UuidBytes,
        before_timestamp: u32,
        before_created_at: f64,
        before_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<RoomMessageDto>, StorageError> {
        check_finite(before_created_at, "before_created_at")?;
        self.with_read_tx(|tx| {
            if !has_room_session_conn(tx, radio_id, session_id)? {
                return Ok(Vec::new());
            }
            let sql = concat!(
                "SELECT ",
                room_message_select_cols!(),
                " FROM room_messages WHERE session_id = ?1 AND timestamp <= ?2 AND (timestamp < ?2 OR (timestamp = ?2 AND created_at < ?3) OR (timestamp = ?2 AND created_at = ?3 AND id < ?4)) ORDER BY timestamp DESC, created_at DESC, id DESC LIMIT ?5;"
            );
            query_all(
                tx,
                sql,
                params![
                    &session_id[..],
                    before_timestamp,
                    before_created_at,
                    &before_id[..],
                    clamp_sql_limit(limit)
                ],
                map_room_message_row,
            )
        })
    }

    pub fn insert_received_room_post_with_rules(
        &self,
        post: &RoomMessageDto,
        radio_id: UuidBytes,
        increment_unread: bool,
        preference: Option<&crate::store::TextRulesPreference>,
    ) -> Result<RoomPostAdmission, StorageError> {
        struct RoomSessionMeta {
            radio_id: UuidBytes,
            last_sync_timestamp: u32,
            unread_count: i64,
            name: String,
        }

        check_finite(post.created_at, "created_at")?;
        let none = RoomPostAdmission {
            saved: None,
            recorded_blocked: false,
        };
        self.with_write_tx(|tx| {
            let Some(meta) = query_opt(
                tx,
                "SELECT radio_id, last_sync_timestamp, unread_count, name
                 FROM remote_node_sessions WHERE id = ?1 LIMIT 1;",
                [&post.session_id[..]],
                |r| {
                    crate::db::row_dto!(r => RoomSessionMeta {
                        radio_id: u 0, last_sync_timestamp: g 1, unread_count: g 2,
                        name: g 3,
                    })
                },
            )? else { return Ok(none); };
            if meta.radio_id != radio_id {
                return Ok(none);
            }
            if has_exact_room_replay_tx(tx, post)?
                || has_recently_blocked_room_tx(tx, radio_id, Some(post.session_id), post)?
            {
                return Ok(none);
            }

            let display_name = find_room_author_name_conn(tx, radio_id, &post.author_key_prefix)?;
            if !post.is_from_self
                && let Some(recorded_blocked) =
                    crate::store::text_rules::evaluate_and_record_text_rule_tx(
                        tx,
                        preference,
                        crate::store::text_rules::TextRuleEvaluation {
                            radio_id,
                            kind: crate::store::TextRulesKind::Room,
                            conversation_id: Some(post.session_id),
                            recorded_conversation_id: Some(post.session_id),
                            sender_prefix: Some(&post.author_key_prefix),
                            sender_timestamp: post.timestamp,
                            wire_text_type: 2,
                            wire_text: post.text.as_bytes(),
                            arrived_at: post.created_at,
                            body: &post.text,
                            conversation_name: Some(meta.name),
                            is_reaction: false,
                        },
                        |tx| {
                            let matching_name =
                                unique_room_author_name_tx(tx, radio_id, &post.author_key_prefix)?;
                            let display_sender = matching_name.clone().or(display_name.clone());
                            Ok((matching_name, display_sender, None))
                        },
                    )?
            {
                return Ok(RoomPostAdmission {
                    saved: None,
                    recorded_blocked,
                });
            }

            let mut saved = post.clone();
            saved.author_name = display_name;
            saved.has_inline_media = has_inline_media_text(&saved.text);
            saved.admitted_seq = insert_room_message_tx(tx, &saved)?;
            let next_unread = if post.is_from_self || !increment_unread {
                meta.unread_count
            } else {
                meta.unread_count.saturating_add(1)
            };
            if !increment_unread {
                tx.execute(
                    "UPDATE remote_node_sessions
                     SET last_sync_timestamp = ?2,
                         last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?3 THEN ?3 ELSE last_message_date END,
                         unread_count = ?4,
                         has_unread_reminder = 0,
                         last_read_watermark = CASE
                             WHEN last_read_watermark IS NULL THEN ?5
                             ELSE MAX(last_read_watermark, ?5)
                         END
                     WHERE id = ?1;",
                    params![
                        &post.session_id[..],
                        meta.last_sync_timestamp.max(post.timestamp),
                        post.created_at,
                        next_unread,
                        saved.admitted_seq,
                    ],
                )?;
            } else {
                tx.execute(
                    "UPDATE remote_node_sessions
                     SET last_sync_timestamp = ?2,
                         last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?3 THEN ?3 ELSE last_message_date END,
                         unread_count = ?4
                     WHERE id = ?1;",
                    params![
                        &post.session_id[..],
                        meta.last_sync_timestamp.max(post.timestamp),
                        post.created_at,
                        next_unread,
                    ],
                )?;
            }
            Ok(RoomPostAdmission { saved: Some(saved), recorded_blocked: false })
        })
    }

    pub fn set_room_read_state(
        &self,
        session_id: UuidBytes,
        is_read: bool,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let changed = if is_read {
                mark_room_read_tx(tx, &session_id)?
            } else {
                tx.execute(
                    "UPDATE remote_node_sessions SET has_unread_reminder = 1 WHERE id = ?1;",
                    [&session_id[..]],
                )?
            };
            if changed == 0 {
                return Err(StorageError::RemoteNodeSessionNotFound);
            }
            Ok(())
        })
    }

    pub fn fetch_failed_room_session_ids(
        &self,
        radio_id: UuidBytes,
    ) -> Result<BTreeSet<UuidBytes>, StorageError> {
        self.with_read_tx(|tx| fetch_failed_room_session_ids_tx(tx, radio_id))
    }

    pub fn mark_failed_sends_seen_for_room(
        &self,
        room_session_id: UuidBytes,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE room_messages
             SET failure_seen = 1
             WHERE session_id = ?1
               AND status = 'failed'
               AND is_from_self != 0
               AND failure_seen = 0;",
            [&room_session_id[..]],
        )?;
        Ok(())
    }
}

pub(crate) fn fetch_failed_room_session_ids_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
) -> Result<BTreeSet<UuidBytes>, StorageError> {
    let session_ids = query_all(
        tx,
        "SELECT id FROM remote_node_sessions WHERE radio_id = ?1;",
        [&radio_id[..]],
        |r| Ok(blob_uuid(r, 0)?),
    )?;
    let mut room_session_ids = BTreeSet::new();
    for chunk in session_ids.chunks(CHUNK_BIND_LIMIT) {
        let sql = format!(
            "SELECT DISTINCT session_id
             FROM room_messages
             WHERE status = 'failed'
               AND is_from_self != 0
               AND failure_seen = 0
               AND session_id IN ({});",
            sql_placeholders(chunk.len(), 1),
        );
        let vals = chunk.iter().map(|s| Value::Blob(s.to_vec()));
        room_session_ids.extend(query_all(
            tx,
            &sql,
            rusqlite::params_from_iter(vals),
            |r| Ok(blob_uuid(r, 0)?),
        )?);
    }
    Ok(room_session_ids)
}
