use crate::backup::dto::{MessageDto, ReactionDto, ReactionStatus};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    PendingSendDestination, PendingSendDto, PendingSendTarget, blob_uuid, check_finite,
    clamp_sql_limit,
    messages::{
        INITIAL_ATTEMPT_COUNT, MESSAGE_DIRECTION_OUTGOING, infer_channel_transport,
        insert_pending_send_assigning_sequence_tx, map_message_row_with_transport,
        message_select_no_preview, resolve_message_dto_transport,
    },
};
use mc1_codecs::media::MessageTransport;
use mc1_codecs::reactions::{
    ChannelReactionTarget, ReactionSummaryEntry, channel_reaction_target_for_transport,
    format_reaction_summary_entries, generate_message_hash, generate_untimed_hash,
    is_parsed_non_mco_reaction, parse_channel_reaction, parse_dm_reaction, parse_reaction_summary,
};
use rusqlite::{OptionalExtension, Row, Transaction, params};

pub const REACTION_STATUS_INCOMING: i64 = ReactionStatus::Incoming.as_i64();
pub const REACTION_STATUS_OUTGOING_PENDING: i64 = ReactionStatus::OutgoingPending.as_i64();
pub const REACTION_STATUS_OUTGOING_SENT: i64 = ReactionStatus::OutgoingSent.as_i64();
pub const REACTION_STATUS_OUTGOING_DELIVERED: i64 = ReactionStatus::OutgoingDelivered.as_i64();
pub const REACTION_STATUS_OUTGOING_FAILED: i64 = ReactionStatus::OutgoingFailed.as_i64();

pub(crate) const REACTION_SELECT_COLS: &str = "id, message_id, emoji, sender_name, message_hash, raw_text, received_at, contact_id, radio_id, status_raw_value, failure_seen";

pub(crate) fn map_reaction_row(r: &Row<'_>) -> Result<ReactionDto, StorageError> {
    let status = ReactionStatus::from_sql_i64(r.get(9)?)?;
    crate::db::row_dto!(r => ReactionDto {
        id: u 0, message_id: u 1, emoji: g 2, sender_name: g 3, message_hash: g 4,
        raw_text: g 5, received_at: g 6, contact_id: ou 7, radio_id: u 8,
        status = status, failure_seen: g 10,
    })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReactionAdmission {
    pub message_id: UuidBytes,
    pub summary: String,
    pub summary_entries: Vec<ReactionSummaryEntry>,
    pub inserted: bool,
}

#[derive(Debug, Clone, PartialEq)]
pub struct OutgoingReactionInput {
    pub id: UuidBytes,
    pub radio_id: UuidBytes,
    pub target_message_id: UuidBytes,
    pub contact_id: Option<UuidBytes>,
    pub channel_id: Option<UuidBytes>,
    pub sender_name: String,
    pub raw_text: String,
    pub timestamp: u32,
    pub created_at: f64,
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
    ($r:expr) => {
        params![
            &$r.id[..],
            &$r.message_id[..],
            &$r.emoji,
            &$r.sender_name,
            &$r.message_hash,
            &$r.raw_text,
            $r.received_at,
            $r.contact_id.as_ref().map(|b| &b[..]),
            &$r.radio_id[..],
            $r.status.as_i64(),
            $r.failure_seen,
        ]
    };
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
         ORDER BY cnt DESC, MIN(received_at) ASC, emoji ASC;",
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

pub(crate) fn admit_reaction_tx(
    tx: &Transaction<'_>,
    dto: &ReactionDto,
) -> Result<Option<ReactionAdmission>, StorageError> {
    check_finite(dto.received_at, "received_at")?;
    let Some((msg_radio_id, msg_contact_id, msg_channel_id, existing_summary)) = tx
        .query_row(
            "SELECT radio_id, contact_id, channel_id, reaction_summary FROM messages WHERE id = ?1 LIMIT 1;",
            [&dto.message_id[..]],
            |r| {
                Ok((
                    blob_uuid(r, 0)?,
                    crate::store::opt_blob_uuid(r, 1)?,
                    crate::store::opt_blob_uuid(r, 2)?,
                    r.get::<_, Option<String>>(3)?,
                ))
            },
        )
        .optional()?
    else {
        return Ok(None);
    };
    if msg_radio_id != dto.radio_id
        || msg_contact_id != dto.contact_id
        || (dto.contact_id.is_some() && msg_channel_id.is_some())
    {
        return Ok(None);
    }

    let inserted = tx.execute(
        "INSERT OR IGNORE INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at, contact_id, radio_id, status_raw_value, failure_seen) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11);",
        reaction_params!(dto),
    )? > 0;

    if !inserted && let Some(summary) = existing_summary {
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
        inserted,
    }))
}

pub(crate) fn fetch_failed_unseen_dm_reactions_tx(
    tx: &Transaction<'_>,
    radio_id: UuidBytes,
) -> Result<Vec<(UuidBytes, f64)>, StorageError> {
    query_all(
        tx,
        "SELECT contact_id, received_at
         FROM reactions
         WHERE contact_id IS NOT NULL
           AND +radio_id = ?1
           AND status_raw_value = 4
           AND failure_seen = 0;",
        [&radio_id[..]],
        |r| Ok((blob_uuid(r, 0)?, r.get::<_, f64>(1)?)),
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
            "SELECT {REACTION_SELECT_COLS} FROM reactions WHERE message_id = ?1 ORDER BY received_at DESC LIMIT ?2;"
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
                 ORDER BY cnt DESC, MIN(received_at) ASC, emoji ASC;",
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
             ORDER BY received_at ASC;"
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
                "UPDATE reactions SET status_raw_value = ?2, failure_seen = ?3 WHERE id = ?1;",
                params![&reaction_id[..], status.as_i64(), next_failure_seen],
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
            let Some(message_id) = query_opt(
                tx,
                "SELECT message_id FROM reactions WHERE id = ?1 LIMIT 1;",
                [&reaction_id[..]],
                |r| Ok(blob_uuid(r, 0)?),
            )?
            else {
                return Ok(None);
            };
            tx.execute("DELETE FROM reactions WHERE id = ?1;", [&reaction_id[..]])?;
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
        check_finite(input.created_at, "created_at")?;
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

            let reaction = ReactionDto {
                id: input.id,
                message_id: target.id,
                emoji,
                sender_name: input.sender_name.clone(),
                message_hash,
                raw_text: input.raw_text.clone(),
                received_at: input.created_at,
                contact_id: input.contact_id,
                radio_id: input.radio_id,
                status: ReactionStatus::OutgoingPending,
                failure_seen: false,
            };
            tx.execute(
                "INSERT INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at, contact_id, radio_id, status_raw_value, failure_seen) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11);",
                reaction_params!(&reaction),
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
                message_text: input.raw_text.clone(),
                message_timestamp: input.timestamp,
                local_node_name: (!is_dm).then(|| input.sender_name.clone()),
                sequence: 0,
                enqueued_at: input.created_at,
                attempt_count: Some(INITIAL_ATTEMPT_COUNT),
                next_wire_attempt: 0,
                ack_codes: None,
                ack_sent_at: None,
                ack_deadline: None,
            };
            pending.sequence = insert_pending_send_assigning_sequence_tx(tx, &pending)?;
            Ok(Some(AdmittedOutgoingReaction {
                reaction,
                pending_send: pending,
            }))
        })
    }
}
