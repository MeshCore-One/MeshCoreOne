use crate::backup::dto::MessageDto;
use crate::codec::uuid_v4::UuidBytes;
use crate::db::{SqliteStore, query_all, query_opt};
use crate::error::StorageError;
use crate::store::clamp_sql_limit;
use crate::store::messages::{map_message_row, message_select_no_preview};
pub use crate::store::reactions::is_hidden_outgoing_reaction;
use rusqlite::{Connection, params};

pub const MAX_INITIAL_PAGE_SIZE: usize = 200;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MessagePageCursor {
    pub sort_date_ms: i64,
    pub timestamp: u32,
    pub created_at_ms: i64,
    pub id: UuidBytes,
}

impl MessagePageCursor {
    pub fn from_message(dto: &MessageDto) -> Self {
        Self {
            sort_date_ms: dto.sort_date_ms,
            timestamp: dto.timestamp,
            created_at_ms: dto.created_at_ms,
            id: dto.id,
        }
    }

    pub fn is_older_than(&self, other: &Self) -> bool {
        self.sort_date_ms
            .cmp(&other.sort_date_ms)
            .then_with(|| self.timestamp.cmp(&other.timestamp))
            .then_with(|| self.created_at_ms.cmp(&other.created_at_ms))
            .then_with(|| self.id.cmp(&other.id))
            .is_lt()
    }

    pub fn is_newer_than(&self, other: &Self) -> bool {
        other.is_older_than(self)
    }

    pub fn boundaries(messages: &[MessageDto]) -> (Option<Self>, Option<Self>) {
        let Some(first) = messages.first() else {
            return (None, None);
        };
        let (mut oldest, mut newest) = (Self::from_message(first), Self::from_message(first));
        for msg in &messages[1..] {
            let cursor = Self::from_message(msg);
            if cursor.is_older_than(&oldest) {
                oldest = cursor;
            }
            if cursor.is_newer_than(&newest) {
                newest = cursor;
            }
        }
        (Some(oldest), Some(newest))
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct MessageCursorPage {
    pub messages: Vec<MessageDto>,
    pub has_more: bool,
    pub boundary_cursor: Option<MessagePageCursor>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct CenteredMessageWindow {
    pub messages: Vec<MessageDto>,
    pub has_more_older: bool,
    pub has_more_newer: bool,
    pub oldest_cursor: Option<MessagePageCursor>,
    pub newest_cursor: Option<MessagePageCursor>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct MessageWindow {
    pub messages: Vec<MessageDto>,
    pub has_more: bool,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct MessageWindowPage {
    pub messages: Vec<MessageDto>,
    pub has_more: bool,
    pub oldest_cursor: Option<MessagePageCursor>,
    pub newest_cursor: Option<MessagePageCursor>,
}

#[derive(Clone, Copy)]
enum WindowScope {
    Dm {
        radio_id: UuidBytes,
        contact_id: UuidBytes,
    },
    Channel {
        radio_id: UuidBytes,
        channel_id: UuidBytes,
    },
}

impl WindowScope {
    fn is_dm(self) -> bool {
        matches!(self, Self::Dm { .. })
    }

    fn matches(self, dto: &MessageDto) -> bool {
        match self {
            Self::Dm {
                radio_id,
                contact_id,
            } => {
                dto.radio_id == radio_id
                    && dto.contact_id == Some(contact_id)
                    && dto.channel_id.is_none()
            }
            Self::Channel {
                radio_id,
                channel_id,
            } => dto.radio_id == radio_id && dto.channel_id == Some(channel_id),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum CursorDirection {
    Older,
    Newer,
}

const BY_ID_SQL: &str = message_select_no_preview!("WHERE id = ?1 LIMIT 1;");
const DM_CURSOR_OLDER_SQL: &str = message_select_no_preview!(
    "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL AND (sort_date_ms, timestamp, created_at_ms, id) < (?3, ?4, ?5, ?6) ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?7;"
);
const DM_CURSOR_NEWER_SQL: &str = message_select_no_preview!(
    "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL AND (sort_date_ms, timestamp, created_at_ms, id) > (?3, ?4, ?5, ?6) ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, id ASC LIMIT ?7;"
);
const CHANNEL_CURSOR_OLDER_SQL: &str = message_select_no_preview!(
    "WHERE channel_id = ?1 AND +radio_id = ?2 AND (sort_date_ms, timestamp, created_at_ms, id) < (?3, ?4, ?5, ?6) ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?7;"
);
const CHANNEL_CURSOR_NEWER_SQL: &str = message_select_no_preview!(
    "WHERE channel_id = ?1 AND +radio_id = ?2 AND (sort_date_ms, timestamp, created_at_ms, id) > (?3, ?4, ?5, ?6) ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, id ASC LIMIT ?7;"
);
const DM_WINDOW_FOR_RADIO_SQL: &str = message_select_no_preview!(
    "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"
);
const DM_WINDOW_OFFSET_SQL: &str = message_select_no_preview!(
    "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3 OFFSET ?4;"
);
const CHANNEL_WINDOW_SQL: &str = message_select_no_preview!(
    "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3;"
);
const CHANNEL_WINDOW_OFFSET_SQL: &str = message_select_no_preview!(
    "WHERE channel_id = ?1 AND +radio_id = ?2 ORDER BY sort_date_ms DESC, timestamp DESC, created_at_ms DESC, id DESC LIMIT ?3 OFFSET ?4;"
);

fn fetch_canonical_page(
    conn: &Connection,
    cursor: MessagePageCursor,
    scope: WindowScope,
    direction: CursorDirection,
    limit: usize,
) -> Result<(Vec<MessageDto>, bool), StorageError> {
    let probe = clamp_sql_limit(limit.saturating_add(1));
    let mut rows = match scope {
        WindowScope::Dm {
            radio_id,
            contact_id,
        } => query_all(
            conn,
            if direction == CursorDirection::Older {
                DM_CURSOR_OLDER_SQL
            } else {
                DM_CURSOR_NEWER_SQL
            },
            params![
                &contact_id[..],
                &radio_id[..],
                cursor.sort_date_ms,
                cursor.timestamp,
                cursor.created_at_ms,
                &cursor.id[..],
                probe
            ],
            map_message_row,
        )?,
        WindowScope::Channel {
            radio_id,
            channel_id,
        } => query_all(
            conn,
            if direction == CursorDirection::Older {
                CHANNEL_CURSOR_OLDER_SQL
            } else {
                CHANNEL_CURSOR_NEWER_SQL
            },
            params![
                &channel_id[..],
                &radio_id[..],
                cursor.sort_date_ms,
                cursor.timestamp,
                cursor.created_at_ms,
                &cursor.id[..],
                probe
            ],
            map_message_row,
        )?,
    };
    let has_more = rows.len() > limit;
    if has_more {
        rows.pop();
    }
    if direction == CursorDirection::Older {
        rows.reverse();
    }
    Ok((rows, has_more))
}

fn fetch_window(
    store: &SqliteStore,
    anchor_sort_date_ms: Option<i64>,
    floor_limit: usize,
    count_fn: impl FnOnce(&Connection, i64, i64) -> rusqlite::Result<i64>,
    rows_fn: impl FnOnce(&Connection, i64) -> Result<Vec<MessageDto>, StorageError>,
) -> Result<MessageWindow, StorageError> {
    store.with_read_tx(|tx| {
        let base_limit = floor_limit.min(MAX_INITIAL_PAGE_SIZE);
        let cap = clamp_sql_limit(MAX_INITIAL_PAGE_SIZE);
        let limit = match anchor_sort_date_ms {
            Some(anchor) => base_limit
                .max(count_fn(tx, anchor, cap)?.max(0) as usize)
                .min(MAX_INITIAL_PAGE_SIZE),
            None => base_limit,
        };
        let mut fetched = rows_fn(tx, clamp_sql_limit(limit.saturating_add(1)))?;
        let has_more = fetched.len() > limit;
        if has_more {
            fetched.pop();
        }
        fetched.reverse();
        Ok(MessageWindow {
            messages: fetched,
            has_more,
        })
    })
}

fn fetch_centered(
    store: &SqliteStore,
    message_id: UuidBytes,
    scope: WindowScope,
    older_count: usize,
    newer_count: usize,
) -> Result<Option<CenteredMessageWindow>, StorageError> {
    store.with_read_tx(|tx| {
        let Some(target) = query_opt(tx, BY_ID_SQL, [&message_id[..]], map_message_row)? else {
            return Ok(None);
        };
        if !scope.matches(&target) || is_hidden_outgoing_reaction(&target, scope.is_dm()) {
            return Ok(None);
        }
        let cursor = MessagePageCursor::from_message(&target);
        let (older, has_more_older) =
            fetch_canonical_page(tx, cursor, scope, CursorDirection::Older, older_count)?;
        let (newer, has_more_newer) =
            fetch_canonical_page(tx, cursor, scope, CursorDirection::Newer, newer_count)?;
        let mut messages = Vec::with_capacity(older.len() + 1 + newer.len());
        messages.extend(older);
        messages.push(target);
        messages.extend(newer);
        let oldest_cursor = messages.first().map(MessagePageCursor::from_message);
        let newest_cursor = messages.last().map(MessagePageCursor::from_message);
        Ok(Some(CenteredMessageWindow {
            messages,
            has_more_older,
            has_more_newer,
            oldest_cursor,
            newest_cursor,
        }))
    })
}

fn fetch_page(
    store: &SqliteStore,
    cursor: MessagePageCursor,
    scope: WindowScope,
    direction: CursorDirection,
    limit: usize,
) -> Result<MessageCursorPage, StorageError> {
    store.with_read(|conn| {
        let (messages, has_more) = fetch_canonical_page(conn, cursor, scope, direction, limit)?;
        let boundary = if direction == CursorDirection::Older {
            messages.first()
        } else {
            messages.last()
        };
        let boundary_cursor = boundary.map(MessagePageCursor::from_message);
        Ok(MessageCursorPage {
            messages,
            has_more,
            boundary_cursor,
        })
    })
}

impl SqliteStore {
    pub fn fetch_dm_message_window(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        anchor_sort_date_ms: Option<i64>,
        floor_limit: usize,
    ) -> Result<MessageWindow, StorageError> {
        fetch_window(
            self,
            anchor_sort_date_ms,
            floor_limit,
            |tx, a, cap| {
                tx.query_row(
                    "SELECT COUNT(*) FROM (SELECT 1 FROM messages WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_id IS NULL AND sort_date_ms >= ?3 LIMIT ?4);",
                    params![&contact_id[..], &radio_id[..], a, cap],
                    |r| r.get(0),
                )
            },
            |tx, lim| {
                query_all(
                    tx,
                    DM_WINDOW_FOR_RADIO_SQL,
                    params![&contact_id[..], &radio_id[..], lim],
                    map_message_row,
                )
            },
        )
    }

    pub fn fetch_channel_message_window(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        anchor_sort_date_ms: Option<i64>,
        floor_limit: usize,
    ) -> Result<MessageWindow, StorageError> {
        fetch_window(
            self,
            anchor_sort_date_ms,
            floor_limit,
            |tx, a, cap| {
                tx.query_row(
                    "SELECT COUNT(*) FROM (SELECT 1 FROM messages WHERE channel_id = ?1 AND +radio_id = ?2 AND sort_date_ms >= ?3 LIMIT ?4);",
                    params![&channel_id[..], &radio_id[..], a, cap],
                    |r| r.get(0),
                )
            },
            |tx, lim| {
                query_all(
                    tx,
                    CHANNEL_WINDOW_SQL,
                    params![&channel_id[..], &radio_id[..], lim],
                    map_message_row,
                )
            },
        )
    }

    pub fn fetch_centered_dm_message_window(
        &self,
        message_id: UuidBytes,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        older_count: usize,
        newer_count: usize,
    ) -> Result<Option<CenteredMessageWindow>, StorageError> {
        fetch_centered(
            self,
            message_id,
            WindowScope::Dm {
                radio_id,
                contact_id,
            },
            older_count,
            newer_count,
        )
    }

    pub fn fetch_centered_channel_message_window(
        &self,
        message_id: UuidBytes,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        older_count: usize,
        newer_count: usize,
    ) -> Result<Option<CenteredMessageWindow>, StorageError> {
        fetch_centered(
            self,
            message_id,
            WindowScope::Channel {
                radio_id,
                channel_id,
            },
            older_count,
            newer_count,
        )
    }

    pub fn fetch_dm_messages_older_than(
        &self,
        cursor: MessagePageCursor,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        limit: usize,
    ) -> Result<MessageCursorPage, StorageError> {
        fetch_page(
            self,
            cursor,
            WindowScope::Dm {
                radio_id,
                contact_id,
            },
            CursorDirection::Older,
            limit,
        )
    }

    pub fn fetch_dm_messages_newer_than(
        &self,
        cursor: MessagePageCursor,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        limit: usize,
    ) -> Result<MessageCursorPage, StorageError> {
        fetch_page(
            self,
            cursor,
            WindowScope::Dm {
                radio_id,
                contact_id,
            },
            CursorDirection::Newer,
            limit,
        )
    }

    pub fn fetch_channel_messages_older_than(
        &self,
        cursor: MessagePageCursor,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        limit: usize,
    ) -> Result<MessageCursorPage, StorageError> {
        fetch_page(
            self,
            cursor,
            WindowScope::Channel {
                radio_id,
                channel_id,
            },
            CursorDirection::Older,
            limit,
        )
    }

    pub fn fetch_channel_messages_newer_than(
        &self,
        cursor: MessagePageCursor,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        limit: usize,
    ) -> Result<MessageCursorPage, StorageError> {
        fetch_page(
            self,
            cursor,
            WindowScope::Channel {
                radio_id,
                channel_id,
            },
            CursorDirection::Newer,
            limit,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn fetch_dm_message_window_page(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        cursor: Option<MessagePageCursor>,
        newer: bool,
        offset: usize,
        limit: usize,
        cancel: Option<&std::sync::atomic::AtomicBool>,
    ) -> Result<MessageWindowPage, StorageError> {
        fetch_window_page(
            self,
            WindowScope::Dm {
                radio_id,
                contact_id,
            },
            cursor,
            newer,
            offset,
            limit,
            cancel,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn fetch_channel_message_window_page(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        cursor: Option<MessagePageCursor>,
        newer: bool,
        offset: usize,
        limit: usize,
        cancel: Option<&std::sync::atomic::AtomicBool>,
    ) -> Result<MessageWindowPage, StorageError> {
        fetch_window_page(
            self,
            WindowScope::Channel {
                radio_id,
                channel_id,
            },
            cursor,
            newer,
            offset,
            limit,
            cancel,
        )
    }
}

fn fetch_window_page(
    store: &SqliteStore,
    scope: WindowScope,
    cursor: Option<MessagePageCursor>,
    newer: bool,
    offset: usize,
    limit: usize,
    cancel: Option<&std::sync::atomic::AtomicBool>,
) -> Result<MessageWindowPage, StorageError> {
    if limit == 0 {
        return Ok(MessageWindowPage::default());
    }
    if cancel.is_some_and(|c| c.load(std::sync::atomic::Ordering::Acquire)) {
        return Err(StorageError::Cancelled);
    }
    store.with_read(|conn| {
        let (messages, has_more) = match cursor {
            Some(cur) => {
                let dir = if newer {
                    CursorDirection::Newer
                } else {
                    CursorDirection::Older
                };
                fetch_canonical_page(conn, cur, scope, dir, limit)?
            }
            None => {
                let probe = clamp_sql_limit(limit.saturating_add(1));
                let sql_offset = clamp_sql_limit(offset);
                let mut rows = match scope {
                    WindowScope::Dm {
                        radio_id,
                        contact_id,
                    } => query_all(
                        conn,
                        DM_WINDOW_OFFSET_SQL,
                        params![&contact_id[..], &radio_id[..], probe, sql_offset],
                        map_message_row,
                    )?,
                    WindowScope::Channel {
                        radio_id,
                        channel_id,
                    } => query_all(
                        conn,
                        CHANNEL_WINDOW_OFFSET_SQL,
                        params![&channel_id[..], &radio_id[..], probe, sql_offset],
                        map_message_row,
                    )?,
                };
                let has_more = rows.len() > limit;
                if has_more {
                    rows.pop();
                }
                rows.reverse();
                (rows, has_more)
            }
        };
        let oldest_cursor = messages.first().map(MessagePageCursor::from_message);
        let newest_cursor = messages.last().map(MessagePageCursor::from_message);
        Ok(MessageWindowPage {
            messages,
            has_more,
            oldest_cursor,
            newest_cursor,
        })
    })
}
