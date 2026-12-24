use crate::backup::dto::MessageDto;
use crate::codec::uuid_v4::UuidBytes;
use crate::db::{SqliteStore, query_all, query_opt};
use crate::error::StorageError;
use crate::store::messages::{
    MessageSummaryRow, map_message_summary_row, message_select_no_preview_with_blob_flag,
};
pub use crate::store::reactions::is_hidden_outgoing_reaction;
use crate::store::{check_finite, check_opt_finite, clamp_sql_limit};
use rusqlite::{Connection, params};

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MessagePageCursor {
    pub sort_date: f64,
    pub timestamp: u32,
    pub created_at: f64,
    pub id: UuidBytes,
}

impl MessagePageCursor {
    pub fn from_message(dto: &MessageDto) -> Self {
        Self {
            sort_date: dto.sort_date,
            timestamp: dto.timestamp,
            created_at: dto.created_at,
            id: dto.id,
        }
    }

    pub fn is_older_than(&self, other: &Self) -> bool {
        self.sort_date
            .total_cmp(&other.sort_date)
            .then_with(|| self.timestamp.cmp(&other.timestamp))
            .then_with(|| self.created_at.total_cmp(&other.created_at))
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
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MessageSummaryCursorPage {
    pub messages: Vec<MessageSummaryRow>,
    pub has_more: bool,
    pub boundary_cursor: Option<MessagePageCursor>,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct CenteredMessageSummaryWindow {
    pub messages: Vec<MessageSummaryRow>,
    pub has_more_older: bool,
    pub has_more_newer: bool,
    pub oldest_cursor: Option<MessagePageCursor>,
    pub newest_cursor: Option<MessagePageCursor>,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MessageSummaryWindow {
    pub messages: Vec<MessageSummaryRow>,
    pub has_more: bool,
}

#[derive(Clone, Copy)]
enum WindowScope {
    Dm {
        radio_id: UuidBytes,
        contact_id: UuidBytes,
    },
    Channel {
        radio_id: UuidBytes,
        channel_index: u8,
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
                    && dto.channel_index.is_none()
            }
            Self::Channel {
                radio_id,
                channel_index,
            } => dto.radio_id == radio_id && dto.channel_index == Some(channel_index),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum CursorDirection {
    Older,
    Newer,
}

const BY_ID_NO_PREVIEW_SQL: &str =
    message_select_no_preview_with_blob_flag!("WHERE id = ?1 LIMIT 1;");
const DM_CURSOR_OLDER_NO_PREVIEW_SQL: &str = message_select_no_preview_with_blob_flag!(
    "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_index IS NULL AND (sort_date, timestamp, created_at, id) < (?3, ?4, ?5, ?6) ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?7;"
);
const DM_CURSOR_NEWER_NO_PREVIEW_SQL: &str = message_select_no_preview_with_blob_flag!(
    "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_index IS NULL AND (sort_date, timestamp, created_at, id) > (?3, ?4, ?5, ?6) ORDER BY sort_date ASC, timestamp ASC, created_at ASC, id ASC LIMIT ?7;"
);
const CHANNEL_CURSOR_OLDER_NO_PREVIEW_SQL: &str = message_select_no_preview_with_blob_flag!(
    "WHERE radio_id = ?1 AND channel_index = ?2 AND (sort_date, timestamp, created_at, id) < (?3, ?4, ?5, ?6) ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?7;"
);
const CHANNEL_CURSOR_NEWER_NO_PREVIEW_SQL: &str = message_select_no_preview_with_blob_flag!(
    "WHERE radio_id = ?1 AND channel_index = ?2 AND (sort_date, timestamp, created_at, id) > (?3, ?4, ?5, ?6) ORDER BY sort_date ASC, timestamp ASC, created_at ASC, id ASC LIMIT ?7;"
);
pub(crate) const DM_WINDOW_FOR_RADIO_NO_PREVIEW_SQL: &str = message_select_no_preview_with_blob_flag!(
    "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_index IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
);
const DM_WINDOW_PAGE_NO_PREVIEW_SQL: &str = message_select_no_preview_with_blob_flag!(
    "WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_index IS NULL ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3 OFFSET ?4;"
);
pub(crate) const CHANNEL_WINDOW_NO_PREVIEW_SQL: &str = message_select_no_preview_with_blob_flag!(
    "WHERE radio_id = ?1 AND channel_index = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3;"
);
const CHANNEL_WINDOW_PAGE_NO_PREVIEW_SQL: &str = message_select_no_preview_with_blob_flag!(
    "WHERE radio_id = ?1 AND channel_index = ?2 ORDER BY sort_date DESC, timestamp DESC, created_at DESC, id DESC LIMIT ?3 OFFSET ?4;"
);

fn fetch_canonical_page(
    conn: &Connection,
    cursor: MessagePageCursor,
    scope: WindowScope,
    direction: CursorDirection,
    limit: usize,
) -> Result<(Vec<MessageSummaryRow>, bool), StorageError> {
    check_finite(cursor.sort_date, "cursor.sort_date")?;
    check_finite(cursor.created_at, "cursor.created_at")?;
    let probe = clamp_sql_limit(limit.saturating_add(1));
    let mut rows = match scope {
        WindowScope::Dm {
            radio_id,
            contact_id,
        } => query_all(
            conn,
            if direction == CursorDirection::Older {
                DM_CURSOR_OLDER_NO_PREVIEW_SQL
            } else {
                DM_CURSOR_NEWER_NO_PREVIEW_SQL
            },
            params![
                &contact_id[..],
                &radio_id[..],
                cursor.sort_date,
                cursor.timestamp,
                cursor.created_at,
                &cursor.id[..],
                probe
            ],
            map_message_summary_row,
        )?,
        WindowScope::Channel {
            radio_id,
            channel_index,
        } => query_all(
            conn,
            if direction == CursorDirection::Older {
                CHANNEL_CURSOR_OLDER_NO_PREVIEW_SQL
            } else {
                CHANNEL_CURSOR_NEWER_NO_PREVIEW_SQL
            },
            params![
                &radio_id[..],
                channel_index,
                cursor.sort_date,
                cursor.timestamp,
                cursor.created_at,
                &cursor.id[..],
                probe
            ],
            map_message_summary_row,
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
    anchor_sort_date: Option<f64>,
    floor_limit: usize,
    count_fn: impl FnOnce(&Connection, f64) -> rusqlite::Result<i64>,
    rows_fn: impl FnOnce(&Connection, i64) -> Result<Vec<MessageSummaryRow>, StorageError>,
) -> Result<MessageSummaryWindow, StorageError> {
    check_opt_finite(anchor_sort_date, "anchor_sort_date")?;
    store.with_read_tx(|tx| {
        let limit = match anchor_sort_date {
            Some(anchor) => floor_limit.max(count_fn(tx, anchor)?.max(0) as usize),
            None => floor_limit,
        };
        let mut fetched = rows_fn(tx, clamp_sql_limit(limit.saturating_add(1)))?;
        let has_more = fetched.len() > limit;
        if has_more {
            fetched.pop();
        }
        fetched.reverse();
        Ok(MessageSummaryWindow {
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
) -> Result<Option<CenteredMessageSummaryWindow>, StorageError> {
    store.with_read_tx(|tx| {
        let Some(target) = query_opt(
            tx,
            BY_ID_NO_PREVIEW_SQL,
            [&message_id[..]],
            map_message_summary_row,
        )?
        else {
            return Ok(None);
        };
        if !scope.matches(&target.message)
            || is_hidden_outgoing_reaction(&target.message, scope.is_dm())
        {
            return Ok(None);
        }
        let cursor = MessagePageCursor::from_message(&target.message);
        let (older, has_more_older) =
            fetch_canonical_page(tx, cursor, scope, CursorDirection::Older, older_count)?;
        let (newer, has_more_newer) =
            fetch_canonical_page(tx, cursor, scope, CursorDirection::Newer, newer_count)?;
        let mut messages = Vec::with_capacity(older.len() + 1 + newer.len());
        messages.extend(older);
        messages.push(target);
        messages.extend(newer);
        let oldest_cursor = messages
            .first()
            .map(|r| MessagePageCursor::from_message(&r.message));
        let newest_cursor = messages
            .last()
            .map(|r| MessagePageCursor::from_message(&r.message));
        Ok(Some(CenteredMessageSummaryWindow {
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
) -> Result<MessageSummaryCursorPage, StorageError> {
    store.with_read(|conn| {
        let (messages, has_more) = fetch_canonical_page(conn, cursor, scope, direction, limit)?;
        let boundary = if direction == CursorDirection::Older {
            messages.first()
        } else {
            messages.last()
        };
        let boundary_cursor = boundary.map(|r| MessagePageCursor::from_message(&r.message));
        Ok(MessageSummaryCursorPage {
            messages,
            has_more,
            boundary_cursor,
        })
    })
}

fn fetch_offset_page(
    store: &SqliteStore,
    sql: &str,
    params: impl rusqlite::Params,
    limit: usize,
) -> Result<MessageSummaryWindow, StorageError> {
    store.with_read(|conn| {
        let mut fetched = query_all(conn, sql, params, map_message_summary_row)?;
        let has_more = fetched.len() > limit;
        if has_more {
            fetched.pop();
        }
        fetched.reverse();
        Ok(MessageSummaryWindow {
            messages: fetched,
            has_more,
        })
    })
}

impl SqliteStore {
    pub fn fetch_dm_message_window_no_preview(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        anchor_sort_date: Option<f64>,
        floor_limit: usize,
    ) -> Result<MessageSummaryWindow, StorageError> {
        fetch_window(
            self,
            anchor_sort_date,
            floor_limit,
            |tx, a| {
                tx.query_row(
                    "SELECT COUNT(*) FROM messages WHERE contact_id = ?1 AND +radio_id = ?2 AND +channel_index IS NULL AND sort_date >= ?3;",
                    params![&contact_id[..], &radio_id[..], a],
                    |r| r.get(0),
                )
            },
            |tx, lim| {
                query_all(
                    tx,
                    DM_WINDOW_FOR_RADIO_NO_PREVIEW_SQL,
                    params![&contact_id[..], &radio_id[..], lim],
                    map_message_summary_row,
                )
            },
        )
    }

    pub fn fetch_channel_message_window_no_preview(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
        anchor_sort_date: Option<f64>,
        floor_limit: usize,
    ) -> Result<MessageSummaryWindow, StorageError> {
        fetch_window(
            self,
            anchor_sort_date,
            floor_limit,
            |tx, a| {
                tx.query_row(
                    "SELECT COUNT(*) FROM messages WHERE radio_id = ?1 AND channel_index = ?2 AND sort_date >= ?3;",
                    params![&radio_id[..], channel_index, a],
                    |r| r.get(0),
                )
            },
            |tx, lim| {
                query_all(
                    tx,
                    CHANNEL_WINDOW_NO_PREVIEW_SQL,
                    params![&radio_id[..], channel_index, lim],
                    map_message_summary_row,
                )
            },
        )
    }

    pub fn fetch_dm_messages_page_no_preview(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        limit: usize,
        offset: usize,
    ) -> Result<MessageSummaryWindow, StorageError> {
        fetch_offset_page(
            self,
            DM_WINDOW_PAGE_NO_PREVIEW_SQL,
            params![
                &contact_id[..],
                &radio_id[..],
                clamp_sql_limit(limit.saturating_add(1)),
                clamp_sql_limit(offset)
            ],
            limit,
        )
    }

    pub fn fetch_channel_messages_page_no_preview(
        &self,
        radio_id: UuidBytes,
        channel_index: u8,
        limit: usize,
        offset: usize,
    ) -> Result<MessageSummaryWindow, StorageError> {
        fetch_offset_page(
            self,
            CHANNEL_WINDOW_PAGE_NO_PREVIEW_SQL,
            params![
                &radio_id[..],
                channel_index,
                clamp_sql_limit(limit.saturating_add(1)),
                clamp_sql_limit(offset)
            ],
            limit,
        )
    }

    pub fn fetch_centered_dm_message_window_no_preview(
        &self,
        message_id: UuidBytes,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        older_count: usize,
        newer_count: usize,
    ) -> Result<Option<CenteredMessageSummaryWindow>, StorageError> {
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

    pub fn fetch_centered_channel_message_window_no_preview(
        &self,
        message_id: UuidBytes,
        radio_id: UuidBytes,
        channel_index: u8,
        older_count: usize,
        newer_count: usize,
    ) -> Result<Option<CenteredMessageSummaryWindow>, StorageError> {
        fetch_centered(
            self,
            message_id,
            WindowScope::Channel {
                radio_id,
                channel_index,
            },
            older_count,
            newer_count,
        )
    }

    pub fn fetch_dm_messages_older_than_no_preview(
        &self,
        cursor: MessagePageCursor,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        limit: usize,
    ) -> Result<MessageSummaryCursorPage, StorageError> {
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

    pub fn fetch_dm_messages_newer_than_no_preview(
        &self,
        cursor: MessagePageCursor,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        limit: usize,
    ) -> Result<MessageSummaryCursorPage, StorageError> {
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

    pub fn fetch_channel_messages_older_than_no_preview(
        &self,
        cursor: MessagePageCursor,
        radio_id: UuidBytes,
        channel_index: u8,
        limit: usize,
    ) -> Result<MessageSummaryCursorPage, StorageError> {
        fetch_page(
            self,
            cursor,
            WindowScope::Channel {
                radio_id,
                channel_index,
            },
            CursorDirection::Older,
            limit,
        )
    }

    pub fn fetch_channel_messages_newer_than_no_preview(
        &self,
        cursor: MessagePageCursor,
        radio_id: UuidBytes,
        channel_index: u8,
        limit: usize,
    ) -> Result<MessageSummaryCursorPage, StorageError> {
        fetch_page(
            self,
            cursor,
            WindowScope::Channel {
                radio_id,
                channel_index,
            },
            CursorDirection::Newer,
            limit,
        )
    }
}
