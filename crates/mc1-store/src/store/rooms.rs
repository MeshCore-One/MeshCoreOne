use crate::backup::dto::{NOTIFICATION_LEVEL_ALL, RemoteNodeSessionDto, RoomMessageDto};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, blob_prefix_upper_bound, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    TextRulesOverride, blob_uuid, check_finite, check_opt_finite, clamp_sql_limit,
    messages::{MESSAGE_STATUS_DELIVERED, MESSAGE_STATUS_FAILED},
    text_rules::parse_opt_override,
};
use meshcore::TextType;
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};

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
        "id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count, notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp, last_message_date"
    };
}
pub(crate) const SESSION_SELECT_COLS: &str = session_select_cols!();

const SESSION_BY_ID_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    " FROM remote_node_sessions WHERE id = ?1 LIMIT 1;"
);
const SESSION_BY_RADIO_ORDERED_LOCAL_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    ", text_rules_override FROM remote_node_sessions WHERE radio_id = ?1 ORDER BY name ASC;"
);
const SESSION_BY_PK_LOCAL_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    ", text_rules_override FROM remote_node_sessions WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;"
);
const SESSION_BY_PREFIX_BOUNDED_LOCAL_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    ", text_rules_override FROM remote_node_sessions WHERE radio_id = ?1 AND public_key >= ?2 AND public_key < ?3 ORDER BY public_key ASC;"
);
const SESSION_BY_PREFIX_UNBOUNDED_LOCAL_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    ", text_rules_override FROM remote_node_sessions WHERE radio_id = ?1 AND public_key >= ?2 ORDER BY public_key ASC;"
);
const SESSION_BY_ID_VISIBLE_LOCAL_SQL: &str = concat!(
    "SELECT ",
    session_select_cols!(),
    ", text_rules_override FROM remote_node_sessions WHERE id = ?1 AND NOT EXISTS (SELECT 1 FROM pending_radio_erases p WHERE p.radio_id = remote_node_sessions.radio_id) LIMIT 1;"
);

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteNodeSessionWithLocalMeta {
    pub session: RemoteNodeSessionDto,
    pub text_rules_override: TextRulesOverride,
}

fn map_session_with_local_row(
    row: &Row<'_>,
) -> Result<RemoteNodeSessionWithLocalMeta, StorageError> {
    let session = map_session_row(row)?;
    let ovr: Option<String> = row.get(19)?;
    Ok(RemoteNodeSessionWithLocalMeta {
        session,
        text_rules_override: parse_opt_override(ovr),
    })
}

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
    })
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

    pub fn fetch_remote_node_session_with_local_meta_by_id_visible(
        &self,
        id: UuidBytes,
    ) -> Result<Option<RemoteNodeSessionWithLocalMeta>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                SESSION_BY_ID_VISIBLE_LOCAL_SQL,
                [&id[..]],
                map_session_with_local_row,
            )
        })
    }

    pub fn fetch_remote_node_sessions_with_local_meta(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<RemoteNodeSessionWithLocalMeta>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                SESSION_BY_RADIO_ORDERED_LOCAL_SQL,
                [&radio_id[..]],
                map_session_with_local_row,
            )
        })
    }

    pub fn fetch_remote_node_session_with_local_meta_by_public_key(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
    ) -> Result<Option<RemoteNodeSessionWithLocalMeta>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                SESSION_BY_PK_LOCAL_SQL,
                params![&radio_id[..], public_key],
                map_session_with_local_row,
            )
        })
    }

    pub fn fetch_remote_node_session_with_local_meta_by_prefix(
        &self,
        radio_id: UuidBytes,
        prefix: &[u8],
    ) -> Result<Option<RemoteNodeSessionWithLocalMeta>, StorageError> {
        if prefix.is_empty() {
            return Ok(None);
        }
        let upper = blob_prefix_upper_bound(prefix);
        self.with_read(|conn| {
            let candidates = match upper {
                Some(ref hi) => query_all(
                    conn,
                    SESSION_BY_PREFIX_BOUNDED_LOCAL_SQL,
                    params![&radio_id[..], prefix, hi.as_slice()],
                    map_session_with_local_row,
                )?,
                None => query_all(
                    conn,
                    SESSION_BY_PREFIX_UNBOUNDED_LOCAL_SQL,
                    params![&radio_id[..], prefix],
                    map_session_with_local_row,
                )?,
            };
            Ok(candidates
                .into_iter()
                .find(|m| m.session.public_key.starts_with(prefix)))
        })
    }

    pub fn fetch_remote_node_sessions_with_local_meta_by_ids(
        &self,
        radio_id: UuidBytes,
        ids: &[UuidBytes],
    ) -> Result<Vec<RemoteNodeSessionWithLocalMeta>, StorageError> {
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        self.with_read(|conn| {
            let mut out = Vec::new();
            for chunk in ids.chunks(crate::store::CHUNK_BIND_LIMIT) {
                let sql = format!(
                    "SELECT {}, text_rules_override FROM remote_node_sessions WHERE radio_id = ?1 AND id IN ({}) ORDER BY name ASC;",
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
                    map_session_with_local_row,
                )?);
            }
            out.sort_by(|a, b| a.session.name.cmp(&b.session.name));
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

    pub fn fetch_remote_node_sessions(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<RemoteNodeSessionDto>, StorageError> {
        Ok(self
            .fetch_remote_node_sessions_with_local_meta(radio_id)?
            .into_iter()
            .map(|s| s.session)
            .collect())
    }

    pub fn save_remote_node_session_dto(
        &self,
        dto: &RemoteNodeSessionDto,
    ) -> Result<(), StorageError> {
        check_finite(dto.latitude, "latitude")?;
        check_finite(dto.longitude, "longitude")?;
        check_opt_finite(dto.last_connected_date, "last_connected_date")?;
        check_opt_finite(dto.last_message_date, "last_message_date")?;
        self.with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO remote_node_sessions (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count, notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp, last_message_date, text_rules_override)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,NULL)
                 ON CONFLICT(id) DO UPDATE SET
                     radio_id=excluded.radio_id, public_key=excluded.public_key, name=excluded.name,
                     role_raw_value=excluded.role_raw_value, latitude=excluded.latitude,
                     longitude=excluded.longitude,
                     permission_level_raw_value=excluded.permission_level_raw_value,
                     last_connected_date=excluded.last_connected_date,
                     last_battery_millivolts=excluded.last_battery_millivolts,
                     last_uptime_seconds=excluded.last_uptime_seconds,
                     last_noise_floor=excluded.last_noise_floor,
                     unread_count=excluded.unread_count,
                     notification_level=excluded.notification_level,
                     last_rx_airtime_seconds=excluded.last_rx_airtime_seconds,
                     neighbor_count=excluded.neighbor_count,
                     last_sync_timestamp=excluded.last_sync_timestamp,
                     last_message_date=excluded.last_message_date;",
                params![
                    &dto.id[..],
                    &dto.radio_id[..],
                    &dto.public_key,
                    &dto.name,
                    dto.role,
                    dto.latitude,
                    dto.longitude,
                    dto.permission_level,
                    dto.last_connected_date,
                    dto.last_battery_millivolts,
                    dto.last_uptime_seconds,
                    dto.last_noise_floor,
                    dto.unread_count,
                    dto.notification_level,
                    dto.is_pinned,
                    dto.last_rx_airtime_seconds,
                    dto.neighbor_count,
                    dto.last_sync_timestamp,
                    dto.last_message_date,
                ],
            )?;
            Ok(())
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
                "INSERT INTO remote_node_sessions (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count, notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp, last_message_date, text_rules_override)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,NULL,NULL,NULL,NULL,0,?9,0,NULL,0,0,NULL,NULL)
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
        let _ = self.exec_write(
            "UPDATE remote_node_sessions SET unread_count = 0 WHERE id = ?1;",
            [&session_id[..]],
        )?;
        Ok(())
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
        "id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status_raw_value, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen"
    };
}
pub(crate) const ROOM_MESSAGE_SELECT_COLS: &str = room_message_select_cols!();

const ROOM_MESSAGE_BY_ID_SQL: &str = concat!(
    "SELECT ",
    room_message_select_cols!(),
    " FROM room_messages WHERE id = ?1 LIMIT 1;"
);
const ROOM_MESSAGE_BY_ID_VISIBLE_SQL: &str = concat!(
    "SELECT ",
    room_message_select_cols!(),
    " FROM room_messages WHERE id = ?1 AND NOT EXISTS (SELECT 1 FROM remote_node_sessions s JOIN pending_radio_erases p ON p.radio_id = s.radio_id WHERE s.id = room_messages.session_id) LIMIT 1;"
);
const ROOM_MESSAGES_PAGED_SQL: &str = concat!(
    "SELECT ",
    room_message_select_cols!(),
    " FROM room_messages WHERE session_id = ?1 ORDER BY timestamp ASC, created_at ASC LIMIT COALESCE(?2, -1) OFFSET COALESCE(?3, 0);"
);
pub(crate) const ROOM_MESSAGE_REPLAY_SQL: &str = "SELECT timestamp, author_key_prefix, text FROM room_messages WHERE session_id = ?1 AND deduplication_key = ?2;";

pub(crate) fn map_room_message_row(row: &Row<'_>) -> Result<RoomMessageDto, StorageError> {
    crate::db::row_dto!(row => RoomMessageDto {
        id: u 0, session_id: u 1, author_key_prefix: g 2, author_name: g 3, text: g 4,
        timestamp: g 5, created_at: g 6, is_from_self: g 7, deduplication_key: g 8,
        status_raw_value: g 9, ack_code: g 10, round_trip_time: g 11, retry_attempt: g 12,
        max_retry_attempts: g 13, failure_seen: g 14,
    })
}

macro_rules! room_message_params {
    ($m:expr) => {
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
            $m.status_raw_value,
            $m.ack_code,
            $m.round_trip_time,
            $m.retry_attempt,
            $m.max_retry_attempts,
            $m.failure_seen,
        ]
    };
}
pub(crate) use room_message_params;

fn insert_room_message_tx(tx: &Transaction<'_>, dto: &RoomMessageDto) -> Result<(), StorageError> {
    check_finite(dto.created_at, "created_at")?;
    tx.execute(
        "INSERT INTO room_messages (id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status_raw_value, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15);",
        room_message_params!(dto),
    )?;
    Ok(())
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
               AND NOT EXISTS (SELECT 1 FROM pending_radio_erases p WHERE p.radio_id = contacts.radio_id)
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
               AND NOT EXISTS (SELECT 1 FROM pending_radio_erases p WHERE p.radio_id = contacts.radio_id)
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
        self.with_write_tx(|tx| {
            let changed = tx.execute(
                "INSERT INTO room_messages (id, session_id, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status_raw_value, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15)
                 ON CONFLICT(id) DO NOTHING;",
                room_message_params!(dto),
            )?;
            Ok(changed > 0)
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

    pub fn fetch_room_message_visible(
        &self,
        id: UuidBytes,
    ) -> Result<Option<RoomMessageDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                ROOM_MESSAGE_BY_ID_VISIBLE_SQL,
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
        status: i64,
        ack_code: Option<u32>,
        round_trip_time: Option<u32>,
    ) -> Result<(), StorageError> {
        self.update_room_msg_status_inner(id, status, Some((ack_code, round_trip_time)), None)
    }

    pub fn update_room_message_retry_status(
        &self,
        id: UuidBytes,
        status: i64,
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
        status: i64,
        ack: Option<(Option<u32>, Option<u32>)>,
        retry: Option<(i64, i64)>,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let Some((prev_status, prev_seen, prev_ack, prev_rtt)) = query_opt(
                tx,
                "SELECT status_raw_value, failure_seen, ack_code, round_trip_time FROM room_messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| Ok((r.get::<_, i64>(0)?, r.get::<_, bool>(1)?, r.get::<_, Option<u32>>(2)?, r.get::<_, Option<u32>>(3)?)),
            )? else { return Ok(()); };
            if prev_status == MESSAGE_STATUS_DELIVERED && status != MESSAGE_STATUS_DELIVERED {
                return Ok(());
            }
            let next_seen = prev_seen && !(status == MESSAGE_STATUS_FAILED && prev_status != MESSAGE_STATUS_FAILED);
            if let Some((ack_code, rtt)) = ack {
                tx.execute(
                    "UPDATE room_messages SET status_raw_value = ?2, failure_seen = ?3, ack_code = ?4, round_trip_time = ?5 WHERE id = ?1;",
                    params![&id[..], status, next_seen, ack_code.or(prev_ack), rtt.or(prev_rtt)],
                )?;
            } else if let Some((attempt, max_attempts)) = retry {
                tx.execute(
                    "UPDATE room_messages SET status_raw_value = ?2, failure_seen = ?3, retry_attempt = ?4, max_retry_attempts = ?5 WHERE id = ?1;",
                    params![&id[..], status, next_seen, attempt, max_attempts],
                )?;
            }
            Ok(())
        })
    }

    pub fn fetch_room_messages(
        &self,
        session_id: UuidBytes,
        limit: Option<usize>,
        offset: Option<usize>,
    ) -> Result<Vec<RoomMessageDto>, StorageError> {
        self.with_read(|conn| query_room_messages_paged(conn, session_id, limit, offset))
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

    pub fn insert_received_room_post(
        &self,
        post: &RoomMessageDto,
        radio_id: UuidBytes,
        increment_unread: bool,
    ) -> Result<Option<RoomMessageDto>, StorageError> {
        let out =
            self.insert_received_room_post_with_rules(post, radio_id, increment_unread, None)?;
        Ok(out.saved)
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
            text_rules_override: Option<String>,
        }

        check_finite(post.created_at, "created_at")?;
        let none = RoomPostAdmission {
            saved: None,
            recorded_blocked: false,
        };
        self.with_write_tx(|tx| {
            let Some(meta) = query_opt(
                tx,
                "SELECT radio_id, last_sync_timestamp, unread_count, name, text_rules_override
                 FROM remote_node_sessions WHERE id = ?1 LIMIT 1;",
                [&post.session_id[..]],
                |r| {
                    crate::db::row_dto!(r => RoomSessionMeta {
                        radio_id: u 0, last_sync_timestamp: g 1, unread_count: g 2,
                        name: g 3, text_rules_override: g 4,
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
                && let Some(pref) = preference
                && !pref.rules().is_empty()
                && pref.effective(
                    crate::store::TextRulesKind::Room,
                    Some(crate::store::TextRulesKey {
                        radio_id,
                        conversation_id: post.session_id,
                    }),
                    parse_opt_override(meta.text_rules_override),
                )
            {
                let matching_name = unique_room_author_name_tx(tx, radio_id, &post.author_key_prefix)?;
                if let Some(rule_match) = pref.first_match(Some(&post.text), matching_name.as_deref()) {
                    let entry = crate::store::RecentlyBlockedMessageDto {
                        id: new_uuid_v4()?,
                        radio_id,
                        conversation_id: Some(post.session_id),
                        sender_prefix: Some(post.author_key_prefix.clone()),
                        sender_timestamp: post.timestamp,
                        text_type_raw_value: Some(2),
                        wire_text: post.text.as_bytes().to_vec(),
                        arrived_at: post.created_at,
                        body: post.text.clone(),
                        sender: matching_name.or(display_name),
                        conversation_name: Some(meta.name),
                        radio_name: crate::store::text_rules::fetch_device_node_name_tx(tx, &radio_id)?,
                        rule_match: Some(rule_match),
                        contact_id: None,
                    };
                    let recorded_blocked = crate::store::text_rules::record_recently_blocked_message_tx(tx, &entry)?;
                    return Ok(RoomPostAdmission { saved: None, recorded_blocked });
                }
            }

            let mut saved = post.clone();
            saved.author_name = display_name;
            insert_room_message_tx(tx, &saved)?;
            let next_unread = if post.is_from_self || !increment_unread {
                meta.unread_count
            } else {
                meta.unread_count.saturating_add(1)
            };
            tx.execute(
                "UPDATE remote_node_sessions SET last_sync_timestamp = ?2, last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?3 THEN ?3 ELSE last_message_date END, unread_count = ?4 WHERE id = ?1;",
                params![&post.session_id[..], meta.last_sync_timestamp.max(post.timestamp), post.created_at, next_unread],
            )?;
            Ok(RoomPostAdmission { saved: Some(saved), recorded_blocked: false })
        })
    }
}
