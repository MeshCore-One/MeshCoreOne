use crate::backup::dto::{MessageDto, ReactionDto};
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    PendingSendDto, blob_uuid, check_finite, clamp_sql_limit,
    messages::{
        INITIAL_ATTEMPT_COUNT, MESSAGE_DIRECTION_OUTGOING, MESSAGE_STATUS_DELIVERED,
        MESSAGE_STATUS_FAILED, MESSAGE_STATUS_PENDING, MESSAGE_STATUS_SENT,
        PENDING_SEND_KIND_CHANNEL, PENDING_SEND_KIND_DM, has_pending_send_tx, insert_message_tx,
        insert_pending_send_assigning_sequence_tx, map_message_row_with_transport,
        message_select_no_preview,
    },
    opt_blob_uuid,
};
use mc1_codecs::media::MessageTransport;
use mc1_codecs::reactions::{
    ChannelReactionTarget, channel_reaction_target_for_transport, generate_message_hash,
    is_parsed_non_mco_reaction, is_reaction_text, parse_channel_reaction, parse_dm_reaction,
};
use rusqlite::{OptionalExtension, Row, Transaction, params};

pub(crate) const REACTION_SELECT_COLS: &str = "id, message_id, emoji, sender_name, message_hash, raw_text, received_at, channel_index, contact_id, radio_id";

pub(crate) fn map_reaction_row(r: &Row<'_>) -> Result<ReactionDto, StorageError> {
    crate::db::row_dto!(r => ReactionDto {
        id: u 0, message_id: u 1, emoji: g 2, sender_name: g 3, message_hash: g 4,
        raw_text: g 5, received_at: g 6, channel_index: g 7, contact_id: ou 8, radio_id: u 9,
    })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReactionAdmission {
    pub message_id: UuidBytes,
    pub summary: String,
    pub inserted: bool,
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

pub(crate) fn admit_reaction_tx(
    tx: &Transaction<'_>,
    dto: &ReactionDto,
) -> Result<Option<ReactionAdmission>, StorageError> {
    check_finite(dto.received_at, "received_at")?;
    let Some((msg_radio_id, msg_contact_id, msg_channel_index, existing_summary)) = tx
        .query_row(
            "SELECT radio_id, contact_id, channel_index, reaction_summary FROM messages WHERE id = ?1 LIMIT 1;",
            [&dto.message_id[..]],
            |r| {
                Ok((
                    blob_uuid(r, 0)?,
                    opt_blob_uuid(r, 1)?,
                    r.get::<_, Option<u8>>(2)?,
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
        || msg_channel_index != dto.channel_index
    {
        return Ok(None);
    }

    let inserted = tx.execute(
        "INSERT OR IGNORE INTO reactions (id, message_id, emoji, sender_name, message_hash, raw_text, received_at, channel_index, contact_id, radio_id) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10);",
        reaction_params!(dto),
    )? > 0;

    if !inserted && let Some(summary) = existing_summary {
        return Ok(Some(ReactionAdmission {
            message_id: dto.message_id,
            summary,
            inserted: false,
        }));
    }

    let grouped = query_all(
        tx,
        "SELECT emoji, COUNT(*) AS cnt FROM reactions WHERE message_id = ?1 GROUP BY emoji ORDER BY cnt DESC, MIN(received_at) ASC, emoji ASC;",
        [&dto.message_id[..]],
        |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)),
    )?;
    let summary = grouped
        .into_iter()
        .map(|(emoji, count)| format!("{emoji}:{count}"))
        .collect::<Vec<_>>()
        .join(",");
    tx.execute(
        "UPDATE messages SET reaction_summary = ?2 WHERE id = ?1;",
        params![&dto.message_id[..], &summary],
    )?;
    Ok(Some(ReactionAdmission {
        message_id: dto.message_id,
        summary,
        inserted,
    }))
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
            $r.channel_index,
            $r.contact_id.as_ref().map(|b| &b[..]),
            &$r.radio_id[..],
        ]
    };
}
pub(crate) use reaction_params;

impl SqliteStore {
    pub fn admit_reaction(
        &self,
        dto: &ReactionDto,
    ) -> Result<Option<ReactionAdmission>, StorageError> {
        self.with_write_tx(|tx| admit_reaction_tx(tx, dto))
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
}

pub fn is_channel_datagram(msg: &MessageDto) -> bool {
    MessageTransport::infer(
        msg.channel_index,
        msg.direction == MESSAGE_DIRECTION_OUTGOING,
        &msg.text,
        msg.sender_timestamp,
        msg.sender_node_name.as_deref(),
        msg.deduplication_key.as_deref(),
    ) != MessageTransport::Text
}

pub(crate) fn is_incoming_channel_datagram(
    channel_index: u8,
    text: &str,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<&str>,
    deduplication_key: Option<&str>,
) -> bool {
    MessageTransport::infer(
        Some(channel_index),
        false,
        text,
        sender_timestamp,
        sender_node_name,
        deduplication_key,
    ) != MessageTransport::Text
}

pub fn channel_reaction_target(
    msg: &MessageDto,
    local_node_name: Option<&str>,
) -> Option<ChannelReactionTarget> {
    let is_outgoing = msg.direction == MESSAGE_DIRECTION_OUTGOING;
    let transport = MessageTransport::resolve(
        msg.transport_raw_value,
        msg.channel_index,
        is_outgoing,
        &msg.text,
        msg.sender_timestamp,
        msg.sender_node_name.as_deref(),
        msg.deduplication_key.as_deref(),
    );
    channel_reaction_target_for_transport(
        transport,
        msg.channel_index,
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
        && msg.status != MESSAGE_STATUS_FAILED
        && is_parsed_non_mco_reaction(&msg.text, is_dm)
}

pub(crate) fn is_hidden_reaction_row(
    has_target: bool,
    text: &str,
    direction: i64,
    status: i64,
    is_dm: bool,
) -> bool {
    if has_target {
        return true;
    }
    if direction == MESSAGE_DIRECTION_OUTGOING {
        return status != MESSAGE_STATUS_FAILED && is_parsed_non_mco_reaction(text, is_dm);
    }
    is_reaction_text(text, is_dm)
}

fn outgoing_reaction_details(
    text: &str,
    channel_index: Option<u8>,
    contact_id: Option<UuidBytes>,
) -> Option<(String, String)> {
    if channel_index.is_some()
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
    channel_index: Option<u8>,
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
        || target.channel_index != channel_index
    {
        return Ok(None);
    }
    if let Some(cid) = contact_id {
        if channel_index.is_some() {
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
    } else if let Some(ch_idx) = channel_index {
        let ch_exists: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM channels WHERE radio_id = ?1 AND channel_index = ?2);",
            params![&radio_id[..], ch_idx],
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

struct OutgoingReactionRow {
    direction: i64,
    status: i64,
    target_id: UuidBytes,
    sender_name: String,
    text: String,
    created_at: f64,
    channel_index: Option<u8>,
    contact_id: Option<UuidBytes>,
    radio_id: UuidBytes,
}

pub(crate) fn stage_outgoing_reaction_tx(
    tx: &Transaction<'_>,
    message_id: UuidBytes,
) -> Result<Option<ReactionAdmission>, StorageError> {
    let Some(msg) = query_opt(
        tx,
        "SELECT direction_raw_value, status_raw_value, reaction_target_message_id, reaction_sender_name, text, created_at, channel_index, contact_id, radio_id FROM messages WHERE id = ?1 AND reaction_target_message_id IS NOT NULL AND reaction_sender_name IS NOT NULL LIMIT 1;",
        [&message_id[..]],
        |r| {
            crate::db::row_dto!(r => OutgoingReactionRow {
                direction: g 0, status: g 1, target_id: u 2, sender_name: g 3, text: g 4,
                created_at: g 5, channel_index: g 6, contact_id: ou 7, radio_id: u 8,
            })
        },
    )?
    else {
        return Ok(None);
    };
    if (msg.status != MESSAGE_STATUS_SENT && msg.status != MESSAGE_STATUS_DELIVERED)
        || msg.direction != MESSAGE_DIRECTION_OUTGOING
    {
        return Ok(None);
    }
    let Some((emoji, message_hash)) =
        outgoing_reaction_details(&msg.text, msg.channel_index, msg.contact_id)
    else {
        return Ok(None);
    };
    let Some((target, _)) = outgoing_reaction_target_tx(
        tx,
        msg.target_id,
        msg.radio_id,
        msg.contact_id,
        msg.channel_index,
    )?
    else {
        return Ok(None);
    };
    let reaction = ReactionDto {
        id: new_uuid_v4()?,
        message_id: target.id,
        emoji,
        sender_name: msg.sender_name,
        message_hash,
        raw_text: msg.text,
        received_at: msg.created_at,
        channel_index: msg.channel_index,
        contact_id: msg.contact_id,
        radio_id: msg.radio_id,
    };
    admit_reaction_tx(tx, &reaction)
}

impl SqliteStore {
    pub fn admit_outgoing_reaction(
        &self,
        message: &MessageDto,
    ) -> Result<Option<MessageDto>, StorageError> {
        if message.direction != MESSAGE_DIRECTION_OUTGOING
            || message.status != MESSAGE_STATUS_PENDING
        {
            return Ok(None);
        }
        let Some(target_id) = message.reaction_target_message_id else {
            return Ok(None);
        };
        let Some(sender_name) = message.reaction_sender_name.as_deref() else {
            return Ok(None);
        };
        let Some((emoji, message_hash)) =
            outgoing_reaction_details(&message.text, message.channel_index, message.contact_id)
        else {
            return Ok(None);
        };
        self.with_write_tx(|tx| {
            let Some((target, transport)) = outgoing_reaction_target_tx(
                tx,
                target_id,
                message.radio_id,
                message.contact_id,
                message.channel_index,
            )?
            else {
                return Ok(None);
            };
            let expected_hash = if target.channel_index.is_some() {
                channel_reaction_target_for_transport(
                    transport,
                    target.channel_index,
                    target.direction == MESSAGE_DIRECTION_OUTGOING,
                    &target.text,
                    target.timestamp,
                    target.sender_timestamp,
                    target.sender_node_name.as_deref(),
                    Some(sender_name),
                )
                .map(|t| t.message_hash)
            } else {
                let ts = target.sender_timestamp.unwrap_or(target.timestamp);
                Some(generate_message_hash(&target.text, ts))
            };
            if expected_hash.as_deref() != Some(message_hash.as_str()) {
                return Ok(None);
            }
            if reaction_exists_tx(tx, target.id, sender_name, &emoji)? {
                return Ok(None);
            }

            let existing_ids = query_all(
                tx,
                "SELECT id, text, channel_index, contact_id FROM messages WHERE reaction_target_message_id = ?1 AND reaction_sender_name = ?2;",
                params![&target.id[..], sender_name],
                |r| {
                    let row_id = blob_uuid(r, 0)?;
                    let row_text: String = r.get(1)?;
                    let row_ch: Option<u8> = r.get(2)?;
                    let row_cid = opt_blob_uuid(r, 3)?;
                    Ok(outgoing_reaction_details(&row_text, row_ch, row_cid)
                        .is_some_and(|(e, _)| e == emoji)
                        .then_some(row_id))
                },
            )?;
            for existing_id in existing_ids.into_iter().flatten() {
                if has_pending_send_tx(tx, existing_id)? {
                    return Ok(None);
                }
            }

            let is_dm = if message.contact_id.is_some() {
                true
            } else if message.channel_index.is_some() {
                false
            } else {
                return Ok(None);
            };
            let pending = PendingSendDto {
                id: new_uuid_v4()?,
                radio_id: message.radio_id,
                message_id: message.id,
                kind_raw_value: if is_dm { PENDING_SEND_KIND_DM } else { PENDING_SEND_KIND_CHANNEL },
                contact_id: is_dm.then_some(message.contact_id).flatten(),
                channel_index: (!is_dm).then_some(message.channel_index).flatten(),
                is_resend: false,
                is_single_attempt: is_dm,
                message_text: if is_dm { String::new() } else { message.text.clone() },
                message_timestamp: if is_dm { 0 } else { message.timestamp },
                local_node_name: (!is_dm).then(|| sender_name.to_owned()),
                sequence: 0,
                enqueued_at: message.created_at,
                attempt_count: Some(INITIAL_ATTEMPT_COUNT),
                next_wire_attempt: 0,
                ack_codes: None,
                ack_sent_at: None,
                ack_deadline: None,
            };

            insert_message_tx(tx, message)?;
            let _ = insert_pending_send_assigning_sequence_tx(tx, &pending)?;
            Ok(Some(message.clone()))
        })
    }
}
