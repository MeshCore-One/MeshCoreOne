use crate::backup::dto::{MessageDto, ReactionDto, ReactionStatus};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::codec::uuid_v5::derive_reaction_id;
use crate::db::{SqliteStore, SyncEntityKind, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    PendingSendDestination, PendingSendDto, PendingSendTarget, blob_uuid, clamp_sql_limit,
    messages::{
        INITIAL_ATTEMPT_COUNT, MESSAGE_DIRECTION_OUTGOING, infer_channel_transport,
        insert_pending_send_assigning_sequence_tx, map_message_row_with_transport,
        message_select_no_preview, resolve_message_dto_transport,
    },
    opt_blob_uuid,
    sync_meta::{clear_tombstone_tx, is_tombstoned_conn, record_tombstone_tx, wall_clock_now_ms},
};
use mc1_codecs::media::MessageTransport;
use mc1_codecs::reactions::{
    ChannelReactionTarget, ReactionSummaryEntry, channel_reaction_target_for_transport,
    format_reaction_summary_entries, generate_message_hash, generate_untimed_hash,
    is_parsed_non_mco_reaction, is_reaction_text, parse_channel_reaction, parse_dm_reaction,
    parse_reaction_summary,
};
use rusqlite::{OptionalExtension, Row, Transaction, params};

const MAX_PENDING_REACTIONS_PER_RADIO: i64 = 256;

pub const REACTION_STATUS_INCOMING: i64 = ReactionStatus::Incoming.as_i64();
pub const REACTION_STATUS_OUTGOING_PENDING: i64 = ReactionStatus::OutgoingPending.as_i64();
pub const REACTION_STATUS_OUTGOING_SENT: i64 = ReactionStatus::OutgoingSent.as_i64();
pub const REACTION_STATUS_OUTGOING_DELIVERED: i64 = ReactionStatus::OutgoingDelivered.as_i64();
pub const REACTION_STATUS_OUTGOING_FAILED: i64 = ReactionStatus::OutgoingFailed.as_i64();

pub(crate) const REACTION_SELECT_COLS: &str = "id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id, status_raw_value, failure_seen, updated_at_ms";

pub(crate) fn map_reaction_row(r: &Row<'_>) -> Result<ReactionDto, StorageError> {
    let status = ReactionStatus::from_sql_i64(r.get(9)?)?;
    crate::db::row_dto!(r => ReactionDto {
        id: u 0, message_id: u 1, emoji: g 2, sender_name: g 3, message_hash: g 4,
        raw_text: g 5, received_at_ms: g 6, contact_id: ou 7, radio_id: u 8,
        status = status, failure_seen: g 10, updated_at_ms: g 11,
    })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReactionAdmission {
    pub message_id: UuidBytes,
    pub summary: String,
    pub summary_entries: Vec<ReactionSummaryEntry>,
    pub inserted: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OutgoingReactionInput {
    pub id: UuidBytes,
    pub radio_id: UuidBytes,
    pub target_message_id: UuidBytes,
    pub contact_id: Option<UuidBytes>,
    pub channel_id: Option<UuidBytes>,
    pub sender_name: String,
    pub raw_text: String,
    pub timestamp: u32,
    pub created_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq)]
pub struct AdmittedOutgoingReaction {
    pub reaction: ReactionDto,
    pub pending_send: PendingSendDto,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReactionStatusUpdate {
    pub updated: bool,
    pub message_id: UuidBytes,
    pub summary: Option<String>,
    pub summary_entries: Vec<ReactionSummaryEntry>,
}

pub(crate) fn reaction_exists_tx(
    tx: &Transaction<'_>,
    message_id: UuidBytes,
    sender_name: &str,
    emoji: &str,
) -> Result<bool, StorageError> {
    query_exists(
        tx,
        "SELECT EXISTS(SELECT 1 FROM reactions WHERE message_id = ?1 AND sender_name = ?2 AND emoji = ?3);",
        params![&message_id[..], sender_name, emoji],
    )
}

macro_rules! reaction_params {
    ($id:expr, $r:expr) => {
        params![
            &$id[..],
            &$r.message_id[..],
            &$r.emoji,
            &$r.sender_name,
            &$r.message_hash,
            &$r.raw_text,
            $r.received_at_ms,
            $r.contact_id.as_ref().map(|b| &b[..]),
            &$r.radio_id[..],
            $r.status.as_i64(),
            $r.failure_seen,
            $r.updated_at_ms,
        ]
    };
}

fn evict_pending_reactions_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
) -> Result<(), StorageError> {
    tx.execute(
        "DELETE FROM local_pending_reactions
         WHERE id IN (
             SELECT id FROM local_pending_reactions
             WHERE radio_id = ?1
             ORDER BY received_at_ms DESC, id DESC
             LIMIT -1 OFFSET ?2
         );",
        params![&radio_id[..], MAX_PENDING_REACTIONS_PER_RADIO],
    )?;
    Ok(())
}

fn buffer_missing_message_reaction_tx(
    tx: &Transaction<'_>,
    effective_id: UuidBytes,
    dto: &ReactionDto,
) -> Result<(), StorageError> {
    if is_tombstoned_conn(tx, SyncEntityKind::Messages, &dto.message_id)? {
        return Ok(());
    }
    if !query_exists(
        tx,
        "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
        [&dto.radio_id[..]],
    )? {
        return Ok(());
    }
    if let Some(cid) = dto.contact_id
        && !query_exists(
            tx,
            "SELECT EXISTS(SELECT 1 FROM contacts WHERE id = ?1 AND radio_id = ?2);",
            params![&cid[..], &dto.radio_id[..]],
        )?
    {
        return Ok(());
    }
    if let Some((existing_id, existing_status_raw)) = query_opt(
        tx,
        "SELECT id, status_raw_value FROM local_pending_reactions
         WHERE radio_id = ?1 AND message_id = ?2 AND sender_name = ?3 AND emoji = ?4
         LIMIT 1;",
        params![
            &dto.radio_id[..],
            &dto.message_id[..],
            &dto.sender_name,
            &dto.emoji
        ],
        |r| Ok((blob_uuid(r, 0)?, r.get::<_, i64>(1)?)),
    )? {
        let existing_status = ReactionStatus::from_sql_i64(existing_status_raw)?;
        let next_status = if dto.status.delivery_rank() > existing_status.delivery_rank() {
            dto.status
        } else {
            existing_status
        };
        tx.execute(
            "UPDATE local_pending_reactions
             SET status_raw_value = ?2,
                 failure_seen = CASE WHEN ?2 != 4 THEN 0 ELSE failure_seen END,
                 received_at_ms = MAX(received_at_ms, ?3)
             WHERE id = ?1;",
            params![&existing_id[..], next_status.as_i64(), dto.received_at_ms],
        )?;
        return Ok(());
    }
    tx.execute(
        "INSERT INTO local_pending_reactions (
            id, radio_id, message_id, contact_id, channel_id, emoji, sender_name,
            message_hash, raw_text, received_at_ms, status_raw_value, failure_seen
         ) VALUES (?1, ?2, ?3, ?4, NULL, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
         ON CONFLICT(id) DO UPDATE SET
             received_at_ms = MAX(local_pending_reactions.received_at_ms, excluded.received_at_ms),
             status_raw_value = excluded.status_raw_value;",
        params![
            &effective_id[..],
            &dto.radio_id[..],
            &dto.message_id[..],
            dto.contact_id.as_ref().map(|b| &b[..]),
            &dto.emoji,
            &dto.sender_name,
            &dto.message_hash,
            &dto.raw_text,
            dto.received_at_ms,
            dto.status.as_i64(),
            dto.failure_seen,
        ],
    )?;
    evict_pending_reactions_tx(tx, &dto.radio_id)
}

pub(crate) fn recompute_message_reaction_summary_tx(
    tx: &Transaction<'_>,
    message_id: UuidBytes,
) -> Result<(Option<String>, Vec<ReactionSummaryEntry>), StorageError> {
    let entries = query_all(
        tx,
        "SELECT emoji, COUNT(*) AS cnt
         FROM reactions
         WHERE message_id = ?1 AND status_raw_value IN (0, 2, 3)
         GROUP BY emoji
         ORDER BY cnt DESC, MIN(received_at_ms) ASC, emoji ASC;",
        [&message_id[..]],
        |r| {
            let count = u32::try_from(r.get::<_, i64>(1)?).unwrap_or(u32::MAX);
            Ok(ReactionSummaryEntry {
                emoji: r.get(0)?,
                count,
            })
        },
    )?;
    let summary = format_reaction_summary_entries(&entries);
    tx.execute(
        "UPDATE messages SET reaction_summary = ?2 WHERE id = ?1;",
        params![&message_id[..], summary.as_deref()],
    )?;
    Ok((summary, entries))
}

fn upsert_reaction_for_known_message_tx(
    tx: &Transaction<'_>,
    effective_id: UuidBytes,
    msg_channel_id: Option<UuidBytes>,
    dto: &ReactionDto,
) -> Result<bool, StorageError> {
    if let Some((existing_id, existing_status_raw)) = query_opt(
        tx,
        "SELECT id, status_raw_value FROM reactions
         WHERE message_id = ?1 AND sender_name = ?2 AND emoji = ?3
         LIMIT 1;",
        params![&dto.message_id[..], &dto.sender_name, &dto.emoji],
        |r| Ok((blob_uuid(r, 0)?, r.get::<_, i64>(1)?)),
    )? {
        let existing_status = ReactionStatus::from_sql_i64(existing_status_raw)?;
        if dto.status.delivery_rank() > existing_status.delivery_rank() {
            let next_updated_at = if dto.updated_at_ms > 0 {
                dto.updated_at_ms
            } else {
                dto.received_at_ms
            };
            tx.execute(
                "UPDATE reactions
                 SET status_raw_value = ?2,
                     failure_seen = 0,
                     received_at_ms = MAX(received_at_ms, ?3),
                     updated_at_ms = ?4
                 WHERE id = ?1;",
                params![
                    &existing_id[..],
                    dto.status.as_i64(),
                    dto.received_at_ms,
                    next_updated_at,
                ],
            )?;
            if matches!(
                dto.status,
                ReactionStatus::Incoming | ReactionStatus::OutgoingDelivered
            ) || (msg_channel_id.is_some() && dto.status == ReactionStatus::OutgoingSent)
            {
                tx.execute(
                    "DELETE FROM local_pending_sends WHERE reaction_id = ?1;",
                    [&existing_id[..]],
                )?;
            }
            return Ok(true);
        }
        return Ok(false);
    }

    Ok(tx.execute(
        "INSERT OR IGNORE INTO reactions (
            id, message_id, emoji, sender_name, message_hash, raw_text,
            received_at_ms, contact_id, radio_id, status_raw_value, failure_seen, updated_at_ms
         ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12);",
        reaction_params!(effective_id, dto),
    )? > 0)
}

pub(crate) fn admit_reaction_tx(
    tx: &Transaction<'_>,
    dto: &ReactionDto,
) -> Result<Option<ReactionAdmission>, StorageError> {
    let effective_id = if dto.id == [0u8; 16] {
        derive_reaction_id(&dto.message_id, &dto.sender_name, &dto.emoji)
    } else {
        dto.id
    };
    let Some((msg_radio_id, msg_contact_id, msg_channel_id, existing_summary)) = tx
        .query_row(
            "SELECT radio_id, contact_id, channel_id, reaction_summary FROM messages WHERE id = ?1 LIMIT 1;",
            [&dto.message_id[..]],
            |r| {
                Ok((
                    blob_uuid(r, 0)?,
                    opt_blob_uuid(r, 1)?,
                    opt_blob_uuid(r, 2)?,
                    r.get::<_, Option<String>>(3)?,
                ))
            },
        )
        .optional()?
    else {
        buffer_missing_message_reaction_tx(tx, effective_id, dto)?;
        return Ok(None);
    };
    if msg_radio_id != dto.radio_id
        || msg_contact_id != dto.contact_id
        || (dto.contact_id.is_some() && msg_channel_id.is_some())
    {
        return Ok(None);
    }

    let changed = upsert_reaction_for_known_message_tx(tx, effective_id, msg_channel_id, dto)?;
    if !changed && let Some(summary) = existing_summary {
        let summary_entries = parse_reaction_summary(&summary);
        return Ok(Some(ReactionAdmission {
            message_id: dto.message_id,
            summary,
            summary_entries,
            inserted: false,
        }));
    }

    let (summary, summary_entries) = recompute_message_reaction_summary_tx(tx, dto.message_id)?;
    Ok(Some(ReactionAdmission {
        message_id: dto.message_id,
        summary: summary.unwrap_or_default(),
        summary_entries,
        inserted: changed,
    }))
}

pub(crate) fn reconcile_pending_reactions_for_message_tx(
    tx: &Transaction<'_>,
    msg: &MessageDto,
) -> Result<Option<ReactionAdmission>, StorageError> {
    struct PendingRow {
        id: UuidBytes,
        emoji: String,
        sender_name: String,
        message_hash: String,
        raw_text: String,
        received_at_ms: i64,
        status: ReactionStatus,
        failure_seen: bool,
    }

    let map_pending = |r: &Row<'_>| -> Result<PendingRow, StorageError> {
        Ok(PendingRow {
            id: blob_uuid(r, 0)?,
            emoji: r.get(1)?,
            sender_name: r.get(2)?,
            message_hash: r.get(3)?,
            raw_text: r.get(4)?,
            received_at_ms: r.get(5)?,
            status: ReactionStatus::from_sql_i64(r.get(6)?)?,
            failure_seen: r.get(7)?,
        })
    };

    let mut matched = query_all(
        tx,
        "SELECT id, emoji, sender_name, message_hash, raw_text, received_at_ms, status_raw_value, failure_seen
         FROM local_pending_reactions
         WHERE radio_id = ?1 AND message_id = ?2
         ORDER BY received_at_ms ASC, id ASC;",
        params![&msg.radio_id[..], &msg.id[..]],
        map_pending,
    )?;

    if let Some(cid) = msg.contact_id
        && msg.channel_id.is_none()
        && !is_reaction_text(&msg.text, true)
    {
        let ts = msg.sender_timestamp.unwrap_or(msg.timestamp);
        let expected_hash = generate_message_hash(&msg.text, ts);
        matched.extend(query_all(
            tx,
            "SELECT id, emoji, sender_name, message_hash, raw_text, received_at_ms, status_raw_value, failure_seen
             FROM local_pending_reactions
             WHERE radio_id = ?1
               AND message_hash = ?2
               AND message_id IS NULL
               AND contact_id = ?3
               AND channel_id IS NULL
             ORDER BY received_at_ms ASC, id ASC;",
            params![&msg.radio_id[..], &expected_hash, &cid[..]],
            map_pending,
        )?);
    } else if let Some(ch_id) = msg.channel_id
        && msg.contact_id.is_none()
    {
        let local_node_name: Option<String> =
            if msg.direction == MESSAGE_DIRECTION_OUTGOING && msg.sender_node_name.is_none() {
                tx.query_row(
                    "SELECT node_name FROM radios WHERE radio_id = ?1 LIMIT 1;",
                    [&msg.radio_id[..]],
                    |r| r.get(0),
                )
                .optional()?
            } else {
                None
            };
        if let Some(target) = channel_reaction_target(msg, local_node_name.as_deref()) {
            let candidates = query_all(
                tx,
                "SELECT id, emoji, sender_name, message_hash, raw_text, received_at_ms, status_raw_value, failure_seen
                 FROM local_pending_reactions
                 WHERE radio_id = ?1
                   AND message_hash = ?2
                   AND message_id IS NULL
                   AND channel_id = ?3
                   AND contact_id IS NULL
                 ORDER BY received_at_ms ASC, id ASC;",
                params![&msg.radio_id[..], &target.message_hash, &ch_id[..]],
                map_pending,
            )?;
            for row in candidates {
                if parse_channel_reaction(&row.raw_text)
                    .is_none_or(|parsed| parsed.target_sender == target.sender_name)
                {
                    matched.push(row);
                }
            }
        }
    }

    if matched.is_empty() {
        return Ok(None);
    }

    let mut any_changed = false;
    let mut del_stmt = tx.prepare("DELETE FROM local_pending_reactions WHERE id = ?1;")?;
    for row in matched {
        let reaction_id = derive_reaction_id(&msg.id, &row.sender_name, &row.emoji);
        let dto = ReactionDto {
            id: reaction_id,
            message_id: msg.id,
            emoji: row.emoji,
            sender_name: row.sender_name,
            message_hash: row.message_hash,
            raw_text: row.raw_text,
            received_at_ms: row.received_at_ms,
            contact_id: msg.contact_id,
            radio_id: msg.radio_id,
            status: row.status,
            failure_seen: row.failure_seen,
            updated_at_ms: 0,
        };
        if upsert_reaction_for_known_message_tx(tx, reaction_id, msg.channel_id, &dto)? {
            any_changed = true;
        }
        del_stmt.execute([&row.id[..]])?;
    }
    drop(del_stmt);

    let (summary, summary_entries) = recompute_message_reaction_summary_tx(tx, msg.id)?;
    Ok(Some(ReactionAdmission {
        message_id: msg.id,
        summary: summary.unwrap_or_default(),
        summary_entries,
        inserted: any_changed,
    }))
}

pub(crate) fn fetch_failed_unseen_dm_reactions_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
) -> Result<Vec<(UuidBytes, i64)>, StorageError> {
    query_all(
        tx,
        "SELECT contact_id, received_at_ms
         FROM reactions
         WHERE contact_id IS NOT NULL
           AND +radio_id = ?1
           AND status_raw_value = 4
           AND failure_seen = 0;",
        [&radio_id[..]],
        |r| Ok((blob_uuid(r, 0)?, r.get::<_, i64>(1)?)),
    )
}

pub(crate) fn fetch_failed_unseen_channel_reactions_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
) -> Result<Vec<UuidBytes>, StorageError> {
    query_all(
        tx,
        "SELECT DISTINCT m.channel_id
         FROM reactions r
         INNER JOIN messages m ON m.id = r.message_id
         WHERE r.contact_id IS NULL
           AND r.radio_id = ?1
           AND r.status_raw_value = 4
           AND r.failure_seen = 0
           AND m.channel_id IS NOT NULL;",
        [&radio_id[..]],
        |r| Ok(blob_uuid(r, 0)?),
    )
}

pub(crate) fn mark_failed_reactions_seen_for_contact_tx(
    tx: &Transaction<'_>,
    contact_id: UuidBytes,
) -> Result<(), StorageError> {
    tx.execute(
        "UPDATE reactions
         SET failure_seen = 1
         WHERE contact_id = ?1
           AND status_raw_value = 4
           AND failure_seen = 0;",
        [&contact_id[..]],
    )?;
    Ok(())
}

pub(crate) fn mark_failed_reactions_seen_for_channel_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
    channel_id: UuidBytes,
) -> Result<(), StorageError> {
    tx.execute(
        "UPDATE reactions
         SET failure_seen = 1
         WHERE contact_id IS NULL
           AND radio_id = ?1
           AND status_raw_value = 4
           AND failure_seen = 0
           AND EXISTS (
               SELECT 1 FROM messages m
               WHERE m.id = reactions.message_id
                 AND m.channel_id = ?2
                 AND m.radio_id = ?1
           );",
        params![&radio_id[..], &channel_id[..]],
    )?;
    Ok(())
}

impl SqliteStore {
    pub fn admit_reaction(
        &self,
        dto: &ReactionDto,
    ) -> Result<Option<ReactionAdmission>, StorageError> {
        self.with_write_tx(|tx| admit_reaction_tx(tx, dto))
    }

    #[allow(clippy::too_many_arguments)]
    pub fn buffer_unmatched_wire_reaction(
        &self,
        radio_id: UuidBytes,
        contact_id: Option<UuidBytes>,
        channel_id: Option<UuidBytes>,
        sender_name: &str,
        emoji: &str,
        message_hash: &str,
        raw_text: &str,
        received_at_ms: i64,
    ) -> Result<(), StorageError> {
        if sender_name.is_empty()
            || emoji.is_empty()
            || message_hash.is_empty()
            || (contact_id.is_some() && channel_id.is_some())
        {
            return Ok(());
        }
        self.with_write_tx(|tx| {
            if !query_exists(
                tx,
                "SELECT EXISTS(SELECT 1 FROM radios WHERE radio_id = ?1);",
                [&radio_id[..]],
            )? {
                return Ok(());
            }
            if let Some(cid) = contact_id
                && !query_exists(
                    tx,
                    "SELECT EXISTS(SELECT 1 FROM contacts WHERE id = ?1 AND radio_id = ?2);",
                    params![&cid[..], &radio_id[..]],
                )?
            {
                return Ok(());
            }
            if let Some(ch_id) = channel_id
                && !query_exists(
                    tx,
                    "SELECT EXISTS(SELECT 1 FROM channels WHERE id = ?1 AND radio_id = ?2);",
                    params![&ch_id[..], &radio_id[..]],
                )?
            {
                return Ok(());
            }
            if let Some(existing_id) = query_opt(
                tx,
                "SELECT id FROM local_pending_reactions
                 WHERE radio_id = ?1
                   AND message_id IS NULL
                   AND contact_id IS ?2
                   AND channel_id IS ?3
                   AND message_hash = ?4
                   AND sender_name = ?5
                   AND emoji = ?6
                 LIMIT 1;",
                params![
                    &radio_id[..],
                    contact_id.as_ref().map(|b| &b[..]),
                    channel_id.as_ref().map(|b| &b[..]),
                    message_hash,
                    sender_name,
                    emoji,
                ],
                |r| Ok(blob_uuid(r, 0)?),
            )? {
                tx.execute(
                    "UPDATE local_pending_reactions
                     SET received_at_ms = MAX(received_at_ms, ?2)
                     WHERE id = ?1;",
                    params![&existing_id[..], received_at_ms],
                )?;
                return Ok(());
            }
            let id = new_uuid_v4()?;
            tx.execute(
                "INSERT INTO local_pending_reactions (
                    id, radio_id, message_id, contact_id, channel_id, emoji, sender_name,
                    message_hash, raw_text, received_at_ms, status_raw_value, failure_seen
                 ) VALUES (?1, ?2, NULL, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, 0);",
                params![
                    &id[..],
                    &radio_id[..],
                    contact_id.as_ref().map(|b| &b[..]),
                    channel_id.as_ref().map(|b| &b[..]),
                    emoji,
                    sender_name,
                    message_hash,
                    raw_text,
                    received_at_ms,
                    ReactionStatus::Incoming.as_i64(),
                ],
            )?;
            evict_pending_reactions_tx(tx, &radio_id)
        })
    }

    pub fn fetch_reaction(
        &self,
        reaction_id: UuidBytes,
    ) -> Result<Option<ReactionDto>, StorageError> {
        let sql = format!("SELECT {REACTION_SELECT_COLS} FROM reactions WHERE id = ?1 LIMIT 1;");
        self.with_read(|conn| query_opt(conn, &sql, [&reaction_id[..]], map_reaction_row))
    }

    pub fn fetch_reactions(
        &self,
        message_id: UuidBytes,
        limit: usize,
    ) -> Result<Vec<ReactionDto>, StorageError> {
        let sql = format!(
            "SELECT {REACTION_SELECT_COLS} FROM reactions WHERE message_id = ?1 ORDER BY received_at_ms DESC LIMIT ?2;"
        );
        self.with_read(|conn| {
            query_all(
                conn,
                &sql,
                params![&message_id[..], clamp_sql_limit(limit)],
                map_reaction_row,
            )
        })
    }

    pub fn fetch_reaction_summary(
        &self,
        message_id: UuidBytes,
    ) -> Result<Vec<ReactionSummaryEntry>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT emoji, COUNT(*) AS cnt
                 FROM reactions
                 WHERE message_id = ?1 AND status_raw_value IN (0, 2, 3)
                 GROUP BY emoji
                 ORDER BY cnt DESC, MIN(received_at_ms) ASC, emoji ASC;",
                [&message_id[..]],
                |r| {
                    let count = u32::try_from(r.get::<_, i64>(1)?).unwrap_or(u32::MAX);
                    Ok(ReactionSummaryEntry {
                        emoji: r.get(0)?,
                        count,
                    })
                },
            )
        })
    }

    pub fn fetch_active_outgoing_reactions(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<ReactionDto>, StorageError> {
        let sql = format!(
            "SELECT {REACTION_SELECT_COLS}
             FROM reactions
             WHERE radio_id = ?1 AND (status_raw_value = 1 OR status_raw_value = 4)
             ORDER BY received_at_ms ASC;"
        );
        self.with_read(|conn| query_all(conn, &sql, [&radio_id[..]], map_reaction_row))
    }

    pub fn reaction_exists(
        &self,
        message_id: UuidBytes,
        sender_name: &str,
        emoji: &str,
    ) -> Result<bool, StorageError> {
        self.with_read(|conn| {
            query_exists(
                conn,
                "SELECT EXISTS(SELECT 1 FROM reactions WHERE message_id = ?1 AND sender_name = ?2 AND emoji = ?3);",
                params![&message_id[..], sender_name, emoji],
            )
        })
    }

    pub fn update_reaction_status(
        &self,
        reaction_id: UuidBytes,
        status: ReactionStatus,
    ) -> Result<Option<ReactionStatusUpdate>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((message_id, prev_status_raw, prev_failure_seen)) = query_opt(
                tx,
                "SELECT message_id, status_raw_value, failure_seen FROM reactions WHERE id = ?1 LIMIT 1;",
                [&reaction_id[..]],
                |r| Ok((blob_uuid(r, 0)?, r.get::<_, i64>(1)?, r.get::<_, bool>(2)?)),
            )?
            else {
                return Ok(None);
            };
            let prev_status = ReactionStatus::from_sql_i64(prev_status_raw)?;
            if prev_status == ReactionStatus::OutgoingDelivered
                && status != ReactionStatus::OutgoingDelivered
            {
                let (summary, summary_entries) =
                    recompute_message_reaction_summary_tx(tx, message_id)?;
                return Ok(Some(ReactionStatusUpdate {
                    updated: false,
                    message_id,
                    summary,
                    summary_entries,
                }));
            }
            let next_failure_seen = if status == ReactionStatus::OutgoingFailed {
                prev_status == ReactionStatus::OutgoingFailed && prev_failure_seen
            } else {
                false
            };
            tx.execute(
                "UPDATE reactions SET status_raw_value = ?2, failure_seen = ?3, updated_at_ms = ?4 WHERE id = ?1;",
                params![&reaction_id[..], status.as_i64(), next_failure_seen, wall_clock_now_ms()],
            )?;
            let (summary, summary_entries) = recompute_message_reaction_summary_tx(tx, message_id)?;
            Ok(Some(ReactionStatusUpdate {
                updated: true,
                message_id,
                summary,
                summary_entries,
            }))
        })
    }

    pub fn delete_reaction(
        &self,
        reaction_id: UuidBytes,
    ) -> Result<Option<ReactionStatusUpdate>, StorageError> {
        self.with_write_tx(|tx| {
            let Some((message_id, radio_id)) = query_opt(
                tx,
                "SELECT message_id, radio_id FROM reactions WHERE id = ?1 LIMIT 1;",
                [&reaction_id[..]],
                |r| Ok((blob_uuid(r, 0)?, blob_uuid(r, 1)?)),
            )?
            else {
                return Ok(None);
            };
            tx.execute("DELETE FROM reactions WHERE id = ?1;", [&reaction_id[..]])?;
            record_tombstone_tx(
                tx,
                SyncEntityKind::Reactions,
                &reaction_id,
                Some(&radio_id),
                wall_clock_now_ms(),
            )?;
            let (summary, summary_entries) = recompute_message_reaction_summary_tx(tx, message_id)?;
            Ok(Some(ReactionStatusUpdate {
                updated: true,
                message_id,
                summary,
                summary_entries,
            }))
        })
    }
}

pub fn is_channel_datagram(msg: &MessageDto) -> bool {
    resolve_message_dto_transport(msg) != MessageTransport::Text
}

pub(crate) fn is_incoming_channel_datagram(
    channel_id: UuidBytes,
    transport_raw_value: Option<u8>,
    text: &str,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<&str>,
    deduplication_key: Option<&str>,
) -> bool {
    let transport = match transport_raw_value {
        Some(raw) => MessageTransport::from_i64(i64::from(raw)),
        None => infer_channel_transport(
            Some(channel_id),
            false,
            text,
            sender_timestamp,
            sender_node_name,
            deduplication_key,
        ),
    };
    transport != MessageTransport::Text
}

pub fn channel_reaction_target(
    msg: &MessageDto,
    local_node_name: Option<&str>,
) -> Option<ChannelReactionTarget> {
    let is_outgoing = msg.direction == MESSAGE_DIRECTION_OUTGOING;
    let transport = resolve_message_dto_transport(msg);
    if transport != MessageTransport::Text
        && let Some(blob) = msg.media_blob.as_deref()
    {
        msg.channel_id?;
        let sender = if is_outgoing {
            msg.sender_node_name.as_deref().or(local_node_name)
        } else {
            msg.sender_node_name.as_deref()
        }?;
        if sender.is_empty() {
            return None;
        }
        return Some(ChannelReactionTarget {
            sender_name: sender.to_owned(),
            message_hash: generate_untimed_hash(blob),
        });
    }
    channel_reaction_target_for_transport(
        transport,
        msg.channel_id.map(|_| 0u8),
        is_outgoing,
        &msg.text,
        msg.timestamp,
        msg.sender_timestamp,
        msg.sender_node_name.as_deref(),
        local_node_name,
    )
}

pub fn is_hidden_outgoing_reaction(msg: &MessageDto, is_dm: bool) -> bool {
    msg.direction == MESSAGE_DIRECTION_OUTGOING
        && !msg.status.is_failed()
        && is_parsed_non_mco_reaction(&msg.text, is_dm)
}

fn outgoing_reaction_details(
    text: &str,
    channel_id: Option<UuidBytes>,
    contact_id: Option<UuidBytes>,
) -> Option<(String, String)> {
    if channel_id.is_some()
        && let Some(parsed) = parse_channel_reaction(text)
    {
        return Some((parsed.emoji, parsed.message_hash));
    }
    if contact_id.is_some()
        && let Some(parsed) = parse_dm_reaction(text)
    {
        return Some((parsed.emoji, parsed.message_hash));
    }
    None
}

fn outgoing_reaction_target_tx(
    tx: &Transaction<'_>,
    target_id: UuidBytes,
    radio_id: UuidBytes,
    contact_id: Option<UuidBytes>,
    channel_id: Option<UuidBytes>,
) -> Result<Option<(MessageDto, MessageTransport)>, StorageError> {
    let Some((target, transport)) = query_opt(
        tx,
        message_select_no_preview!("WHERE id = ?1 LIMIT 1;"),
        [&target_id[..]],
        map_message_row_with_transport,
    )?
    else {
        return Ok(None);
    };
    if target.radio_id != radio_id
        || target.contact_id != contact_id
        || target.channel_id != channel_id
    {
        return Ok(None);
    }
    if let Some(cid) = contact_id {
        if channel_id.is_some() {
            return Ok(None);
        }
        let contact_radio: Option<UuidBytes> = tx
            .query_row(
                "SELECT radio_id FROM contacts WHERE id = ?1 LIMIT 1;",
                [&cid[..]],
                |r| blob_uuid(r, 0),
            )
            .optional()?;
        if contact_radio != Some(radio_id) {
            return Ok(None);
        }
    } else if let Some(ch_id) = channel_id {
        let ch_exists: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM channels WHERE id = ?1 AND radio_id = ?2);",
            params![&ch_id[..], &radio_id[..]],
            |r| r.get(0),
        )?;
        if !ch_exists {
            return Ok(None);
        }
    } else {
        return Ok(None);
    }
    Ok(Some((target, transport)))
}

impl SqliteStore {
    pub fn admit_outgoing_reaction(
        &self,
        input: &OutgoingReactionInput,
    ) -> Result<Option<AdmittedOutgoingReaction>, StorageError> {
        if input.sender_name.is_empty() {
            return Ok(None);
        }
        let destination = match (input.contact_id, input.channel_id) {
            (Some(cid), None) => PendingSendDestination::Direct(cid),
            (None, Some(ch_id)) => PendingSendDestination::Channel(ch_id),
            _ => return Ok(None),
        };
        let Some((emoji, message_hash)) =
            outgoing_reaction_details(&input.raw_text, input.channel_id, input.contact_id)
        else {
            return Ok(None);
        };
        self.with_write_tx(|tx| {
            let Some((target, _)) = outgoing_reaction_target_tx(
                tx,
                input.target_message_id,
                input.radio_id,
                input.contact_id,
                input.channel_id,
            )?
            else {
                return Ok(None);
            };
            let expected_hash = if target.channel_id.is_some() {
                channel_reaction_target(&target, Some(&input.sender_name)).map(|t| t.message_hash)
            } else {
                let ts = target.sender_timestamp.unwrap_or(target.timestamp);
                Some(generate_message_hash(&target.text, ts))
            };
            if expected_hash.as_deref() != Some(message_hash.as_str()) {
                return Ok(None);
            }
            if reaction_exists_tx(tx, target.id, &input.sender_name, &emoji)? {
                return Ok(None);
            }

            let reaction_id = if input.id == [0u8; 16] {
                derive_reaction_id(&target.id, &input.sender_name, &emoji)
            } else {
                input.id
            };
            clear_tombstone_tx(tx, SyncEntityKind::Reactions, &reaction_id)?;
            let reaction = ReactionDto {
                id: reaction_id,
                message_id: target.id,
                emoji,
                sender_name: input.sender_name.clone(),
                message_hash,
                raw_text: input.raw_text.clone(),
                received_at_ms: input.created_at_ms,
                contact_id: input.contact_id,
                radio_id: input.radio_id,
                status: ReactionStatus::OutgoingPending,
                failure_seen: false,
                updated_at_ms: 0,
            };
            tx.execute(
                "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at_ms, contact_id, radio_id, status_raw_value, failure_seen, updated_at_ms) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12);",
                reaction_params!(reaction_id, &reaction),
            )?;

            let is_dm = matches!(destination, PendingSendDestination::Direct(_));
            let mut pending = PendingSendDto {
                id: new_uuid_v4()?,
                radio_id: input.radio_id,
                target: PendingSendTarget::ReactionSend {
                    reaction_id: reaction.id,
                    destination,
                },
                is_resend: false,
                is_single_attempt: is_dm,
                is_transmitted: false,
                message_text: input.raw_text.clone(),
                message_timestamp: input.timestamp,
                local_node_name: (!is_dm).then(|| input.sender_name.clone()),
                sequence: 0,
                enqueued_at_ms: input.created_at_ms,
                attempt_count: Some(INITIAL_ATTEMPT_COUNT),
                next_wire_attempt: 0,
                ack_codes: None,
                ack_sent_at_ms: None,
                ack_deadline_ms: None,
            };
            pending.sequence = insert_pending_send_assigning_sequence_tx(tx, &pending)?;
            Ok(Some(AdmittedOutgoingReaction {
                reaction,
                pending_send: pending,
            }))
        })
    }
}
