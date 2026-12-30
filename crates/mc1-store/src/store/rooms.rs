use crate::backup::dto::{
    BroadcastDeliveryStatus, NOTIFICATION_LEVEL_ALL, RemoteAdminTargetDto, RoomMembershipDto,
    RoomMessageDto, RoomMessageStatus, RoomPostAuthor,
};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{
    SqliteStore, blob_prefix_upper_bound, query_all, query_exists, query_opt, sql_placeholders,
};
use crate::error::StorageError;
use crate::store::{
    CHUNK_BIND_LIMIT, OrphanedSecret, SecretScope, blob_uuid, check_finite, check_opt_finite,
    clamp_sql_limit, messages::compute_text_searchable_override, next_admitted_seq_tx,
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
pub struct RoomMembershipPresentation {
    pub radio_id: UuidBytes,
    pub public_key: Vec<u8>,
    pub name: String,
    pub latitude: f64,
    pub longitude: f64,
}

#[derive(Debug, Clone, PartialEq)]
pub struct RemoteAdminTargetPresentation {
    pub radio_id: UuidBytes,
    pub public_key: Vec<u8>,
    pub name: String,
    pub role: u8,
    pub latitude: f64,
    pub longitude: f64,
}

macro_rules! room_membership_join_cols {
    () => {
        "m.id, m.radio_id, m.public_key, m.name, m.latitude, m.longitude, m.permission_level_raw_value, m.last_connected_date, m.unread_count, m.notification_level, m.is_pinned, m.last_message_date, m.last_read_watermark, m.has_unread_reminder, COALESCE(rsc.last_sync_timestamp, 0)"
    };
}
pub(crate) const ROOM_MEMBERSHIP_EXPORT_SELECT_COLS: &str = "id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value, last_connected_date, unread_count, notification_level, is_pinned, last_message_date, last_read_watermark, has_unread_reminder, 0";
pub(crate) const ROOM_MEMBERSHIP_STAGE_COLS: &str = "id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value, last_connected_date, unread_count, notification_level, is_pinned, last_message_date";

macro_rules! remote_admin_target_select_cols {
    () => {
        "id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date"
    };
}
pub(crate) const REMOTE_ADMIN_TARGET_SELECT_COLS: &str = remote_admin_target_select_cols!();
pub(crate) const REMOTE_ADMIN_TARGET_STAGE_COLS: &str = remote_admin_target_select_cols!();

const ROOM_MEMBERSHIP_FROM: &str =
    "FROM room_memberships m LEFT JOIN room_sync_cursors rsc ON rsc.room_membership_id = m.id";

const ROOM_MEMBERSHIP_BY_RADIO_ORDERED_SQL: &str = concat!(
    "SELECT ",
    room_membership_join_cols!(),
    " FROM room_memberships m LEFT JOIN room_sync_cursors rsc ON rsc.room_membership_id = m.id WHERE m.radio_id = ?1 ORDER BY m.name ASC;"
);
const ROOM_MEMBERSHIP_BY_PK_SQL: &str = concat!(
    "SELECT ",
    room_membership_join_cols!(),
    " FROM room_memberships m LEFT JOIN room_sync_cursors rsc ON rsc.room_membership_id = m.id WHERE m.radio_id = ?1 AND m.public_key = ?2 LIMIT 1;"
);
const ROOM_MEMBERSHIP_BY_PREFIX_BOUNDED_SQL: &str = concat!(
    "SELECT ",
    room_membership_join_cols!(),
    " FROM room_memberships m LEFT JOIN room_sync_cursors rsc ON rsc.room_membership_id = m.id WHERE m.radio_id = ?1 AND m.public_key >= ?2 AND m.public_key < ?3 ORDER BY m.public_key ASC;"
);
const ROOM_MEMBERSHIP_BY_PREFIX_UNBOUNDED_SQL: &str = concat!(
    "SELECT ",
    room_membership_join_cols!(),
    " FROM room_memberships m LEFT JOIN room_sync_cursors rsc ON rsc.room_membership_id = m.id WHERE m.radio_id = ?1 AND m.public_key >= ?2 ORDER BY m.public_key ASC;"
);
const ROOM_MEMBERSHIP_BY_ID_SQL: &str = concat!(
    "SELECT ",
    room_membership_join_cols!(),
    " FROM room_memberships m LEFT JOIN room_sync_cursors rsc ON rsc.room_membership_id = m.id WHERE m.id = ?1 LIMIT 1;"
);

const REMOTE_ADMIN_TARGET_BY_RADIO_ORDERED_SQL: &str = concat!(
    "SELECT ",
    remote_admin_target_select_cols!(),
    " FROM remote_admin_targets WHERE radio_id = ?1 ORDER BY name ASC;"
);
const REMOTE_ADMIN_TARGET_BY_PK_SQL: &str = concat!(
    "SELECT ",
    remote_admin_target_select_cols!(),
    " FROM remote_admin_targets WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;"
);
const REMOTE_ADMIN_TARGET_BY_PREFIX_BOUNDED_SQL: &str = concat!(
    "SELECT ",
    remote_admin_target_select_cols!(),
    " FROM remote_admin_targets WHERE radio_id = ?1 AND public_key >= ?2 AND public_key < ?3 ORDER BY public_key ASC;"
);
const REMOTE_ADMIN_TARGET_BY_PREFIX_UNBOUNDED_SQL: &str = concat!(
    "SELECT ",
    remote_admin_target_select_cols!(),
    " FROM remote_admin_targets WHERE radio_id = ?1 AND public_key >= ?2 ORDER BY public_key ASC;"
);
const REMOTE_ADMIN_TARGET_BY_ID_SQL: &str = concat!(
    "SELECT ",
    remote_admin_target_select_cols!(),
    " FROM remote_admin_targets WHERE id = ?1 LIMIT 1;"
);

macro_rules! room_membership_stage_params {
    ($m:expr) => {
        params![
            &$m.id[..],
            &$m.radio_id[..],
            &$m.public_key,
            &$m.name,
            $m.latitude,
            $m.longitude,
            $m.permission_level,
            $m.last_connected_date,
            $m.unread_count,
            $m.notification_level,
            $m.is_pinned,
            $m.last_message_date,
        ]
    };
}
pub(crate) use room_membership_stage_params;

macro_rules! remote_admin_target_stage_params {
    ($t:expr) => {
        params![
            &$t.id[..],
            &$t.radio_id[..],
            &$t.public_key,
            &$t.name,
            $t.role,
            $t.latitude,
            $t.longitude,
            $t.permission_level,
            $t.last_connected_date,
        ]
    };
}
pub(crate) use remote_admin_target_stage_params;

pub(crate) fn map_room_membership_row(row: &Row<'_>) -> Result<RoomMembershipDto, StorageError> {
    crate::db::row_dto!(row => RoomMembershipDto {
        id: u 0, radio_id: u 1, public_key: g 2, name: g 3, latitude: g 4,
        longitude: g 5, permission_level: g 6, last_connected_date: g 7,
        unread_count: g 8, notification_level: g 9, is_pinned: g 10,
        last_message_date: g 11, last_read_watermark: g 12,
        has_unread_reminder: g 13, last_sync_timestamp: g 14,
    })
}

pub(crate) fn map_remote_admin_target_row(
    row: &Row<'_>,
) -> Result<RemoteAdminTargetDto, StorageError> {
    crate::db::row_dto!(row => RemoteAdminTargetDto {
        id: u 0, radio_id: u 1, public_key: g 2, name: g 3, role: g 4,
        latitude: g 5, longitude: g 6, permission_level: g 7,
        last_connected_date: g 8,
    })
}

fn upsert_room_sync_cursor_tx(
    tx: &Transaction<'_>,
    room_membership_id: &UuidBytes,
    sync_timestamp: u32,
) -> Result<(), StorageError> {
    tx.execute(
        "INSERT INTO room_sync_cursors (room_membership_id, last_sync_timestamp)
         VALUES (?1, ?2)
         ON CONFLICT(room_membership_id) DO UPDATE SET
             last_sync_timestamp = MAX(room_sync_cursors.last_sync_timestamp, excluded.last_sync_timestamp);",
        params![&room_membership_id[..], sync_timestamp],
    )?;
    Ok(())
}

fn mark_room_read_tx(
    tx: &Transaction<'_>,
    room_membership_id: &UuidBytes,
) -> Result<usize, StorageError> {
    let max_seq: Option<i64> = tx.query_row(
        "SELECT MAX(admitted_seq) FROM room_messages WHERE room_membership_id = ?1;",
        [&room_membership_id[..]],
        |r| r.get(0),
    )?;
    let changed = tx.execute(
        "UPDATE room_memberships
         SET unread_count = 0,
             has_unread_reminder = 0,
             last_read_watermark = CASE
                 WHEN ?2 IS NULL THEN last_read_watermark
                 WHEN last_read_watermark IS NULL THEN ?2
                 ELSE MAX(last_read_watermark, ?2)
             END
         WHERE id = ?1;",
        params![&room_membership_id[..], max_seq],
    )?;
    Ok(changed)
}

fn fetch_room_membership_by_id_conn(
    conn: &Connection,
    id: &UuidBytes,
) -> Result<Option<RoomMembershipDto>, StorageError> {
    query_opt(
        conn,
        ROOM_MEMBERSHIP_BY_ID_SQL,
        [&id[..]],
        map_room_membership_row,
    )
}

fn fetch_remote_admin_target_by_id_conn(
    conn: &Connection,
    id: &UuidBytes,
) -> Result<Option<RemoteAdminTargetDto>, StorageError> {
    query_opt(
        conn,
        REMOTE_ADMIN_TARGET_BY_ID_SQL,
        [&id[..]],
        map_remote_admin_target_row,
    )
}

impl SqliteStore {
    pub fn fetch_room_membership_by_id(
        &self,
        id: UuidBytes,
    ) -> Result<Option<RoomMembershipDto>, StorageError> {
        self.with_read(|conn| fetch_room_membership_by_id_conn(conn, &id))
    }

    pub fn fetch_room_memberships(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<RoomMembershipDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                ROOM_MEMBERSHIP_BY_RADIO_ORDERED_SQL,
                [&radio_id[..]],
                map_room_membership_row,
            )
        })
    }

    pub fn fetch_room_membership_by_public_key(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
    ) -> Result<Option<RoomMembershipDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                ROOM_MEMBERSHIP_BY_PK_SQL,
                params![&radio_id[..], public_key],
                map_room_membership_row,
            )
        })
    }

    pub fn fetch_room_membership_by_prefix(
        &self,
        radio_id: UuidBytes,
        prefix: &[u8],
    ) -> Result<Option<RoomMembershipDto>, StorageError> {
        if prefix.is_empty() {
            return Ok(None);
        }
        let upper = blob_prefix_upper_bound(prefix);
        self.with_read(|conn| {
            let candidates = match upper {
                Some(ref hi) => query_all(
                    conn,
                    ROOM_MEMBERSHIP_BY_PREFIX_BOUNDED_SQL,
                    params![&radio_id[..], prefix, hi.as_slice()],
                    map_room_membership_row,
                )?,
                None => query_all(
                    conn,
                    ROOM_MEMBERSHIP_BY_PREFIX_UNBOUNDED_SQL,
                    params![&radio_id[..], prefix],
                    map_room_membership_row,
                )?,
            };
            Ok(candidates
                .into_iter()
                .find(|m| m.public_key.starts_with(prefix)))
        })
    }

    pub fn fetch_room_memberships_by_ids(
        &self,
        radio_id: UuidBytes,
        ids: &[UuidBytes],
    ) -> Result<Vec<RoomMembershipDto>, StorageError> {
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        self.with_read(|conn| {
            let mut out = Vec::new();
            for chunk in ids.chunks(CHUNK_BIND_LIMIT) {
                let sql = format!(
                    "SELECT {} {} WHERE m.radio_id = ?1 AND m.id IN ({}) ORDER BY m.name ASC;",
                    room_membership_join_cols!(),
                    ROOM_MEMBERSHIP_FROM,
                    sql_placeholders(chunk.len(), 2),
                );
                let mut values = Vec::with_capacity(1 + chunk.len());
                values.push(Value::Blob(radio_id.to_vec()));
                values.extend(chunk.iter().map(|id| Value::Blob(id.to_vec())));
                out.extend(query_all(
                    conn,
                    &sql,
                    rusqlite::params_from_iter(values),
                    map_room_membership_row,
                )?);
            }
            out.sort_by(|a, b| a.name.cmp(&b.name));
            Ok(out)
        })
    }

    pub fn reuse_or_create_room_membership(
        &self,
        presentation: &RoomMembershipPresentation,
    ) -> Result<RoomMembershipDto, StorageError> {
        check_finite(presentation.latitude, "latitude")?;
        check_finite(presentation.longitude, "longitude")?;
        self.with_write_tx(|tx| {
            let new_id = new_uuid_v4()?;
            let membership_id: UuidBytes = tx.query_row(
                "INSERT INTO room_memberships (id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value, last_connected_date, unread_count, notification_level, is_pinned, last_message_date)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,NULL,0,?8,0,NULL)
                 ON CONFLICT(radio_id, public_key) DO UPDATE SET
                     name = excluded.name,
                     latitude = excluded.latitude,
                     longitude = excluded.longitude
                 RETURNING id;",
                params![
                    &new_id[..],
                    &presentation.radio_id[..],
                    &presentation.public_key,
                    &presentation.name,
                    presentation.latitude,
                    presentation.longitude,
                    ROOM_PERMISSION_GUEST,
                    NOTIFICATION_LEVEL_ALL,
                ],
                |r| blob_uuid(r, 0),
            )?;
            fetch_room_membership_by_id_conn(tx, &membership_id)?
                .ok_or(StorageError::RoomMembershipNotFound)
        })
    }

    pub fn update_room_membership_login(
        &self,
        id: UuidBytes,
        permission_level: u8,
        connected_at: Option<f64>,
    ) -> Result<(), StorageError> {
        if permission_level > ROOM_PERMISSION_ADMIN {
            return Err(StorageError::InvalidData("invalid permission level"));
        }
        check_opt_finite(connected_at, "connected_at")?;
        let _ = self.exec_write(
            "UPDATE room_memberships SET permission_level_raw_value = ?2, last_connected_date = COALESCE(?3, last_connected_date) WHERE id = ?1;",
            params![&id[..], permission_level, connected_at],
        )?;
        Ok(())
    }

    pub fn fetch_room_sync_cursor(
        &self,
        room_membership_id: UuidBytes,
    ) -> Result<u32, StorageError> {
        self.with_read(|conn| {
            let cursor: Option<u32> = conn
                .query_row(
                    "SELECT last_sync_timestamp FROM room_sync_cursors WHERE room_membership_id = ?1 LIMIT 1;",
                    [&room_membership_id[..]],
                    |r| r.get(0),
                )
                .optional()?;
            Ok(cursor.unwrap_or(0))
        })
    }

    pub fn update_room_sync_cursor(
        &self,
        room_membership_id: UuidBytes,
        sync_timestamp: u32,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            if !query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM room_memberships WHERE id = ?1);",
                [&room_membership_id[..]],
            )? {
                return Err(StorageError::RoomMembershipNotFound);
            }
            upsert_room_sync_cursor_tx(tx, &room_membership_id, sync_timestamp)
        })
    }

    pub fn update_room_activity(
        &self,
        room_membership_id: UuidBytes,
        sync_timestamp: Option<u32>,
        now_epoch_secs: f64,
    ) -> Result<(), StorageError> {
        check_finite(now_epoch_secs, "now_epoch_secs")?;
        self.with_write_tx(|tx| {
            if !query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM room_memberships WHERE id = ?1);",
                [&room_membership_id[..]],
            )? {
                return Ok(());
            }
            if let Some(ts) = sync_timestamp {
                upsert_room_sync_cursor_tx(tx, &room_membership_id, ts)?;
            }
            tx.execute(
                "UPDATE room_memberships
                 SET last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?2 THEN ?2 ELSE last_message_date END
                 WHERE id = ?1;",
                params![&room_membership_id[..], now_epoch_secs],
            )?;
            Ok(())
        })
    }

    pub fn reset_room_unread_count(
        &self,
        room_membership_id: UuidBytes,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            mark_room_read_tx(tx, &room_membership_id)?;
            Ok(())
        })
    }

    pub fn clear_room_conversation(
        &self,
        room_membership_id: UuidBytes,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            tx.execute(
                "DELETE FROM room_messages WHERE room_membership_id = ?1;",
                [&room_membership_id[..]],
            )?;
            tx.execute(
                "UPDATE room_memberships
                 SET unread_count = 0,
                     last_read_watermark = NULL,
                     has_unread_reminder = 0,
                     last_message_date = NULL
                 WHERE id = ?1;",
                [&room_membership_id[..]],
            )?;
            Ok(())
        })
    }

    pub fn set_room_notification_level(
        &self,
        room_membership_id: UuidBytes,
        level: u8,
    ) -> Result<(), StorageError> {
        if level > NOTIFICATION_LEVEL_ALL {
            return Err(StorageError::InvalidData("invalid notification level"));
        }
        self.exec_write_checked(
            "UPDATE room_memberships SET notification_level = ?2 WHERE id = ?1;",
            params![&room_membership_id[..], level],
            StorageError::RoomMembershipNotFound,
        )
    }

    pub fn set_room_pinned(
        &self,
        room_membership_id: UuidBytes,
        is_pinned: bool,
    ) -> Result<(), StorageError> {
        self.exec_write_checked(
            "UPDATE room_memberships SET is_pinned = ?2 WHERE id = ?1;",
            params![&room_membership_id[..], is_pinned],
            StorageError::RoomMembershipNotFound,
        )
    }

    pub fn delete_room_membership(
        &self,
        id: UuidBytes,
    ) -> Result<Option<OrphanedSecret>, StorageError> {
        self.with_write_tx(|tx| {
            let meta = query_opt(
                tx,
                "SELECT radio_id, public_key FROM room_memberships WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| Ok((blob_uuid(r, 0)?, r.get::<_, Vec<u8>>(1)?)),
            )?;
            if let Some((radio_id, public_key)) = meta {
                tx.execute(
                    "DELETE FROM recently_blocked_messages WHERE radio_id = ?1 AND conversation_id = ?2;",
                    params![&radio_id[..], &id[..]],
                )?;
                tx.execute("DELETE FROM room_memberships WHERE id = ?1;", [&id[..]])?;
                if !public_key.is_empty()
                    && !query_exists(
                        tx,
                        "SELECT EXISTS(SELECT 1 FROM room_memberships WHERE public_key = ?1);",
                        [public_key.as_slice()],
                    )?
                {
                    return Ok(Some(OrphanedSecret {
                        scope: SecretScope::RoomMember,
                        public_key,
                    }));
                }
            }
            Ok(None)
        })
    }

    pub fn fetch_remote_admin_target_by_id(
        &self,
        id: UuidBytes,
    ) -> Result<Option<RemoteAdminTargetDto>, StorageError> {
        self.with_read(|conn| fetch_remote_admin_target_by_id_conn(conn, &id))
    }

    pub fn fetch_remote_admin_targets(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<RemoteAdminTargetDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                REMOTE_ADMIN_TARGET_BY_RADIO_ORDERED_SQL,
                [&radio_id[..]],
                map_remote_admin_target_row,
            )
        })
    }

    pub fn fetch_remote_admin_target_by_public_key(
        &self,
        radio_id: UuidBytes,
        public_key: &[u8],
    ) -> Result<Option<RemoteAdminTargetDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                REMOTE_ADMIN_TARGET_BY_PK_SQL,
                params![&radio_id[..], public_key],
                map_remote_admin_target_row,
            )
        })
    }

    pub fn fetch_remote_admin_target_by_prefix(
        &self,
        radio_id: UuidBytes,
        prefix: &[u8],
    ) -> Result<Option<RemoteAdminTargetDto>, StorageError> {
        if prefix.is_empty() {
            return Ok(None);
        }
        let upper = blob_prefix_upper_bound(prefix);
        self.with_read(|conn| {
            let candidates = match upper {
                Some(ref hi) => query_all(
                    conn,
                    REMOTE_ADMIN_TARGET_BY_PREFIX_BOUNDED_SQL,
                    params![&radio_id[..], prefix, hi.as_slice()],
                    map_remote_admin_target_row,
                )?,
                None => query_all(
                    conn,
                    REMOTE_ADMIN_TARGET_BY_PREFIX_UNBOUNDED_SQL,
                    params![&radio_id[..], prefix],
                    map_remote_admin_target_row,
                )?,
            };
            Ok(candidates
                .into_iter()
                .find(|t| t.public_key.starts_with(prefix)))
        })
    }

    pub fn fetch_remote_admin_targets_by_ids(
        &self,
        radio_id: UuidBytes,
        ids: &[UuidBytes],
    ) -> Result<Vec<RemoteAdminTargetDto>, StorageError> {
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        self.with_read(|conn| {
            let mut out = Vec::new();
            for chunk in ids.chunks(CHUNK_BIND_LIMIT) {
                let sql = format!(
                    "SELECT {} FROM remote_admin_targets WHERE radio_id = ?1 AND id IN ({}) ORDER BY name ASC;",
                    REMOTE_ADMIN_TARGET_SELECT_COLS,
                    sql_placeholders(chunk.len(), 2),
                );
                let mut values = Vec::with_capacity(1 + chunk.len());
                values.push(Value::Blob(radio_id.to_vec()));
                values.extend(chunk.iter().map(|id| Value::Blob(id.to_vec())));
                out.extend(query_all(
                    conn,
                    &sql,
                    rusqlite::params_from_iter(values),
                    map_remote_admin_target_row,
                )?);
            }
            out.sort_by(|a, b| a.name.cmp(&b.name));
            Ok(out)
        })
    }

    pub fn reuse_or_create_remote_admin_target(
        &self,
        presentation: &RemoteAdminTargetPresentation,
    ) -> Result<RemoteAdminTargetDto, StorageError> {
        if !(REMOTE_NODE_ROLE_REPEATER..=REMOTE_NODE_ROLE_SENSOR).contains(&presentation.role) {
            return Err(StorageError::InvalidData(
                "invalid remote admin target role",
            ));
        }
        check_finite(presentation.latitude, "latitude")?;
        check_finite(presentation.longitude, "longitude")?;
        self.with_write_tx(|tx| {
            let new_id = new_uuid_v4()?;
            let target_id: UuidBytes = tx.query_row(
                "INSERT INTO remote_admin_targets (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,NULL)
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
                ],
                |r| blob_uuid(r, 0),
            )?;
            fetch_remote_admin_target_by_id_conn(tx, &target_id)?
                .ok_or(StorageError::RemoteAdminTargetNotFound)
        })
    }

    pub fn update_remote_admin_target_login(
        &self,
        id: UuidBytes,
        permission_level: u8,
        connected_at: Option<f64>,
    ) -> Result<(), StorageError> {
        if permission_level > ROOM_PERMISSION_ADMIN {
            return Err(StorageError::InvalidData("invalid permission level"));
        }
        check_opt_finite(connected_at, "connected_at")?;
        let _ = self.exec_write(
            "UPDATE remote_admin_targets SET permission_level_raw_value = ?2, last_connected_date = COALESCE(?3, last_connected_date) WHERE id = ?1;",
            params![&id[..], permission_level, connected_at],
        )?;
        Ok(())
    }

    pub fn delete_remote_admin_target(
        &self,
        id: UuidBytes,
    ) -> Result<Option<OrphanedSecret>, StorageError> {
        self.with_write_tx(|tx| {
            let public_key = query_opt(
                tx,
                "SELECT public_key FROM remote_admin_targets WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| Ok(r.get::<_, Vec<u8>>(0)?),
            )?;
            if let Some(public_key) = public_key {
                tx.execute("DELETE FROM remote_admin_targets WHERE id = ?1;", [&id[..]])?;
                if !public_key.is_empty()
                    && !query_exists(
                        tx,
                        "SELECT EXISTS(SELECT 1 FROM remote_admin_targets WHERE public_key = ?1);",
                        [public_key.as_slice()],
                    )?
                {
                    return Ok(Some(OrphanedSecret {
                        scope: SecretScope::RemoteAdmin,
                        public_key,
                    }));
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
        "admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at, deduplication_key, status, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen, has_inline_media"
    };
}
pub(crate) const ROOM_MESSAGE_INSERT_COLS: &str =
    concat!(room_message_select_cols!(), ", searchable_text_override");
pub(crate) const ROOM_MESSAGE_STAGE_COLS: &str = "id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at, deduplication_key, status, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen, has_inline_media, searchable_text_override";

const ROOM_MESSAGE_BY_ID_SQL: &str = concat!(
    "SELECT ",
    room_message_select_cols!(),
    " FROM room_messages WHERE id = ?1 LIMIT 1;"
);
const ROOM_MESSAGES_PAGED_SQL: &str = concat!(
    "SELECT ",
    room_message_select_cols!(),
    " FROM room_messages WHERE room_membership_id = ?1 ORDER BY timestamp ASC, created_at ASC LIMIT COALESCE(?2, -1) OFFSET COALESCE(?3, 0);"
);
pub(crate) const ROOM_MESSAGE_REPLAY_SQL: &str = "SELECT timestamp, author_kind, author_key_prefix, text FROM room_messages WHERE room_membership_id = ?1 AND deduplication_key = ?2;";

pub(crate) fn map_room_message_row(row: &Row<'_>) -> Result<RoomMessageDto, StorageError> {
    let author_kind: String = row.get(3)?;
    let author_prefix: Option<Vec<u8>> = row.get(4)?;
    let author = RoomPostAuthor::from_sql(&author_kind, author_prefix.as_deref())?;
    let status_raw: String = row.get(10)?;
    let status = RoomMessageStatus::from_sql(author.is_self(), &status_raw)?;
    crate::db::row_dto!(row => RoomMessageDto {
        admitted_seq: g 0, id: u 1, room_membership_id: u 2, author = author, author_name: g 5,
        text: g 6, timestamp: g 7, created_at: g 8,
        deduplication_key: g 9, status = status, ack_code: g 11, round_trip_time: g 12,
        retry_attempt: g 13, max_retry_attempts: g 14, failure_seen: g 15, has_inline_media: g 16,
    })
}

macro_rules! room_message_stage_params {
    ($m:expr, $has_inline_media:expr, $searchable_override:expr) => {
        params![
            &$m.id[..],
            &$m.room_membership_id[..],
            $m.author.sql_kind(),
            $m.author.sql_prefix_bytes(),
            $m.author_name.as_deref(),
            &$m.text,
            $m.timestamp,
            $m.created_at,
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
    if dto.author.is_self() && dto.author_name.is_some() {
        return Err(StorageError::InvalidData(
            "self_local room message must not carry author_name",
        ));
    }
    if dto.author
        == (RoomPostAuthor::Remote {
            prefix: Some([0; 4]),
        })
    {
        return Err(StorageError::InvalidData(
            "remote room message author prefix must not be all zeros",
        ));
    }
    if !dto.status.matches_context(dto.author.is_self()) {
        return Err(StorageError::InvalidData(
            "room message status does not match author",
        ));
    }
    let admitted_seq = next_admitted_seq_tx(tx)?;
    let has_inline_media = has_inline_media_text(&dto.text);
    let searchable_override = compute_text_searchable_override(&dto.text);
    tx.execute(
        "INSERT INTO room_messages (admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at, deduplication_key, status, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen, has_inline_media, searchable_text_override) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18);",
        params![
            admitted_seq,
            &dto.id[..],
            &dto.room_membership_id[..],
            dto.author.sql_kind(),
            dto.author.sql_prefix_bytes(),
            dto.author_name.as_deref(),
            &dto.text,
            dto.timestamp,
            dto.created_at,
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
    let mut rows = stmt.query(params![
        &post.room_membership_id[..],
        &post.deduplication_key
    ])?;
    while let Some(r) = rows.next()? {
        let ts: u32 = r.get(0)?;
        let author_kind: String = r.get(1)?;
        let prefix: Option<Vec<u8>> = r.get(2)?;
        let text: String = r.get(3)?;
        let ex_author = RoomPostAuthor::from_sql(&author_kind, prefix.as_deref())?;
        if ts == post.timestamp
            && ex_author == post.author
            && text.as_bytes() == post.text.as_bytes()
        {
            return Ok(true);
        }
    }
    Ok(false)
}

fn query_room_messages_paged(
    conn: &Connection,
    room_membership_id: UuidBytes,
    limit: Option<usize>,
    offset: Option<usize>,
) -> Result<Vec<RoomMessageDto>, StorageError> {
    query_all(
        conn,
        ROOM_MESSAGES_PAGED_SQL,
        params![
            &room_membership_id[..],
            limit.map(clamp_sql_limit),
            offset.map(clamp_sql_limit),
        ],
        map_room_message_row,
    )
}

fn has_room_membership_conn(
    conn: &Connection,
    radio_id: UuidBytes,
    room_membership_id: UuidBytes,
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM room_memberships WHERE id = ?1 AND radio_id = ?2);",
        params![&room_membership_id[..], &radio_id[..]],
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
        post.author.sql_prefix_bytes(),
        post.timestamp,
        Some(TextType::Signed as u8),
        post.text.as_bytes(),
    )
}

impl SqliteStore {
    pub fn insert_outgoing_room_message(&self, dto: &RoomMessageDto) -> Result<bool, StorageError> {
        check_finite(dto.created_at, "created_at")?;
        if !dto.author.is_self() || !matches!(dto.status, RoomMessageStatus::Outgoing(_)) {
            return Err(StorageError::InvalidData(
                "outgoing room message requires self_local author and outgoing status",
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
                 INNER JOIN room_memberships m ON m.id = rm.room_membership_id
                 WHERE m.radio_id = ?1
                   AND m.public_key = ?2
                   AND rm.author_kind = 'self_local';",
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
            let Some((author_kind, prev_status_raw, prev_seen, prev_ack, prev_rtt)) = query_opt(
                tx,
                "SELECT author_kind, status, failure_seen, ack_code, round_trip_time FROM room_messages WHERE id = ?1 LIMIT 1;",
                [&id[..]],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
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
            if author_kind != "self_local" {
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
        room_membership_id: UuidBytes,
        limit: Option<usize>,
        offset: Option<usize>,
    ) -> Result<Vec<RoomMessageDto>, StorageError> {
        self.with_read_tx(|tx| {
            if !has_room_membership_conn(tx, radio_id, room_membership_id)? {
                return Ok(Vec::new());
            }
            query_room_messages_paged(tx, room_membership_id, limit, offset)
        })
    }

    pub fn fetch_room_messages_newest_first_for_radio(
        &self,
        radio_id: UuidBytes,
        room_membership_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<RoomMessageDto>, StorageError> {
        self.with_read_tx(|tx| {
            if !has_room_membership_conn(tx, radio_id, room_membership_id)? {
                return Ok(Vec::new());
            }
            let sql = concat!(
                "SELECT ",
                room_message_select_cols!(),
                " FROM room_messages WHERE room_membership_id = ?1 ORDER BY timestamp DESC, created_at DESC, id DESC LIMIT ?2;"
            );
            query_all(
                tx,
                sql,
                params![&room_membership_id[..], clamp_sql_limit(limit)],
                map_room_message_row,
            )
        })
    }

    pub fn fetch_room_messages_before_for_radio(
        &self,
        radio_id: UuidBytes,
        room_membership_id: UuidBytes,
        before_timestamp: u32,
        before_created_at: f64,
        before_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<RoomMessageDto>, StorageError> {
        check_finite(before_created_at, "before_created_at")?;
        self.with_read_tx(|tx| {
            if !has_room_membership_conn(tx, radio_id, room_membership_id)? {
                return Ok(Vec::new());
            }
            let sql = concat!(
                "SELECT ",
                room_message_select_cols!(),
                " FROM room_messages WHERE room_membership_id = ?1 AND timestamp <= ?2 AND (timestamp < ?2 OR (timestamp = ?2 AND created_at < ?3) OR (timestamp = ?2 AND created_at = ?3 AND id < ?4)) ORDER BY timestamp DESC, created_at DESC, id DESC LIMIT ?5;"
            );
            query_all(
                tx,
                sql,
                params![
                    &room_membership_id[..],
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
        struct RoomMembershipMeta {
            radio_id: UuidBytes,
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
                "SELECT radio_id, unread_count, name
                 FROM room_memberships WHERE id = ?1 LIMIT 1;",
                [&post.room_membership_id[..]],
                |r| {
                    crate::db::row_dto!(r => RoomMembershipMeta {
                        radio_id: u 0, unread_count: g 1, name: g 2,
                    })
                },
            )? else {
                return Ok(none);
            };
            if meta.radio_id != radio_id {
                return Ok(none);
            }
            if has_exact_room_replay_tx(tx, post)?
                || has_recently_blocked_room_tx(tx, radio_id, Some(post.room_membership_id), post)?
            {
                return Ok(none);
            }

            let is_from_self = post.author.is_self();
            let remote_prefix = post.author.remote_prefix();
            let display_name = match remote_prefix {
                Some(prefix) => find_room_author_name_conn(tx, radio_id, &prefix)?,
                None => None,
            };
            if !is_from_self
                && let Some(recorded_blocked) =
                    crate::store::text_rules::evaluate_and_record_text_rule_tx(
                        tx,
                        preference,
                        crate::store::text_rules::TextRuleEvaluation {
                            radio_id,
                            kind: crate::store::TextRulesKind::Room,
                            conversation_id: Some(post.room_membership_id),
                            recorded_conversation_id: Some(post.room_membership_id),
                            sender_prefix: remote_prefix.as_ref().map(|p| &p[..]),
                            sender_timestamp: post.timestamp,
                            wire_text_type: 2,
                            wire_text: post.text.as_bytes(),
                            arrived_at: post.created_at,
                            body: &post.text,
                            conversation_name: Some(meta.name),
                            is_reaction: false,
                        },
                        |tx| {
                            let matching_name = match remote_prefix {
                                Some(prefix) => unique_room_author_name_tx(tx, radio_id, &prefix)?,
                                None => None,
                            };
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
            saved.author_name = if is_from_self { None } else { display_name };
            saved.has_inline_media = has_inline_media_text(&saved.text);
            saved.admitted_seq = insert_room_message_tx(tx, &saved)?;
            upsert_room_sync_cursor_tx(tx, &post.room_membership_id, post.timestamp)?;
            let next_unread = if is_from_self || !increment_unread {
                meta.unread_count
            } else {
                meta.unread_count.saturating_add(1)
            };
            if !increment_unread {
                tx.execute(
                    "UPDATE room_memberships
                     SET last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?2 THEN ?2 ELSE last_message_date END,
                         unread_count = ?3,
                         has_unread_reminder = 0,
                         last_read_watermark = CASE
                             WHEN last_read_watermark IS NULL THEN ?4
                             ELSE MAX(last_read_watermark, ?4)
                         END
                     WHERE id = ?1;",
                    params![
                        &post.room_membership_id[..],
                        post.created_at,
                        next_unread,
                        saved.admitted_seq,
                    ],
                )?;
            } else {
                tx.execute(
                    "UPDATE room_memberships
                     SET last_message_date = CASE WHEN last_message_date IS NULL OR last_message_date < ?2 THEN ?2 ELSE last_message_date END,
                         unread_count = ?3
                     WHERE id = ?1;",
                    params![&post.room_membership_id[..], post.created_at, next_unread],
                )?;
            }
            Ok(RoomPostAdmission {
                saved: Some(saved),
                recorded_blocked: false,
            })
        })
    }

    pub fn set_room_read_state(
        &self,
        room_membership_id: UuidBytes,
        is_read: bool,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let changed = if is_read {
                mark_room_read_tx(tx, &room_membership_id)?
            } else {
                tx.execute(
                    "UPDATE room_memberships SET has_unread_reminder = 1 WHERE id = ?1;",
                    [&room_membership_id[..]],
                )?
            };
            if changed == 0 {
                return Err(StorageError::RoomMembershipNotFound);
            }
            Ok(())
        })
    }

    pub fn fetch_failed_room_membership_ids(
        &self,
        radio_id: UuidBytes,
    ) -> Result<BTreeSet<UuidBytes>, StorageError> {
        self.with_read_tx(|tx| fetch_failed_room_membership_ids_tx(tx, radio_id))
    }

    pub fn mark_failed_sends_seen_for_room(
        &self,
        room_membership_id: UuidBytes,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "UPDATE room_messages
             SET failure_seen = 1
             WHERE room_membership_id = ?1
               AND status = 'failed'
               AND author_kind = 'self_local'
               AND failure_seen = 0;",
            [&room_membership_id[..]],
        )?;
        Ok(())
    }
}

pub(crate) fn fetch_failed_room_membership_ids_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
) -> Result<BTreeSet<UuidBytes>, StorageError> {
    let membership_ids = query_all(
        tx,
        "SELECT id FROM room_memberships WHERE radio_id = ?1;",
        [&radio_id[..]],
        |r| Ok(blob_uuid(r, 0)?),
    )?;
    let mut room_membership_ids = BTreeSet::new();
    for chunk in membership_ids.chunks(CHUNK_BIND_LIMIT) {
        let sql = format!(
            "SELECT DISTINCT room_membership_id
             FROM room_messages
             WHERE status = 'failed'
               AND author_kind = 'self_local'
               AND failure_seen = 0
               AND room_membership_id IN ({});",
            sql_placeholders(chunk.len(), 1),
        );
        let vals = chunk.iter().map(|s| Value::Blob(s.to_vec()));
        room_membership_ids.extend(query_all(
            tx,
            &sql,
            rusqlite::params_from_iter(vals),
            |r| Ok(blob_uuid(r, 0)?),
        )?);
    }
    Ok(room_membership_ids)
}
