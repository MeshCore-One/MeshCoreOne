use crate::backup::dto::BlockedChannelSenderDto;
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::{SqliteStore, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    RecentlyBlockedMessageDto, TextRuleMatch, TextRulesConversation, TextRulesKey, TextRulesKind,
    TextRulesOverride, TextRulesPreference, blob_uuid, check_finite,
    devices::{is_radio_erase_pending_tx, query_device_opt},
    rooms::REMOTE_NODE_ROLE_ROOM_SERVER,
};
use meshcore::ContactType;
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};
use std::collections::{BTreeSet, HashMap, HashSet};

pub(crate) const BLOCKED_SENDER_SELECT_COLS: &str = "id, radio_id, name, date_blocked";

pub(crate) fn map_blocked_sender_row(r: &Row<'_>) -> Result<BlockedChannelSenderDto, StorageError> {
    Ok(BlockedChannelSenderDto {
        id: blob_uuid(r, 0)?,
        radio_id: blob_uuid(r, 1)?,
        name: r.get(2)?,
        date_blocked: r.get(3)?,
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChannelTextRulesDecision {
    Allowed,
    Suppressed { recorded: bool },
}

pub struct ChannelTextRulesInput<'a> {
    pub radio_id: UuidBytes,
    pub channel_index: u8,
    pub sender_timestamp: u32,
    pub wire_text_type: u8,
    pub wire_text: &'a [u8],
    pub field_sender: Option<&'a str>,
    pub field_body: &'a str,
    pub arrived_at: f64,
    pub is_reaction: bool,
}

pub(crate) fn parse_opt_override(raw: Option<String>) -> TextRulesOverride {
    raw.as_deref()
        .map_or(TextRulesOverride::Inherit, TextRulesOverride::parse)
}

pub(crate) const fn override_to_db(choice: TextRulesOverride) -> Option<&'static str> {
    match choice {
        TextRulesOverride::Inherit => None,
        TextRulesOverride::On => Some("on"),
        TextRulesOverride::Off => Some("off"),
    }
}

#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) fn migration_override_to_db(raw: &str) -> Option<&str> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed == "inherit" {
        None
    } else {
        Some(trimmed)
    }
}

fn find_conversation_row_conn(
    conn: &Connection,
    kind: TextRulesKind,
    key: TextRulesKey,
) -> Result<Option<(String, Option<String>)>, StorageError> {
    match kind {
        TextRulesKind::DirectMessage => query_opt(
            conn,
            "SELECT COALESCE(NULLIF(TRIM(nickname), ''), name), text_rules_override
             FROM contacts
             WHERE radio_id = ?1 AND id = ?2 AND type_raw_value = ?3 LIMIT 1;",
            params![
                &key.radio_id[..],
                &key.conversation_id[..],
                ContactType::Chat.as_byte()
            ],
            |r| Ok((r.get(0)?, r.get(1)?)),
        ),
        TextRulesKind::Room => query_opt(
            conn,
            "SELECT name, text_rules_override
             FROM remote_node_sessions
             WHERE radio_id = ?1 AND id = ?2 AND role_raw_value = ?3 LIMIT 1;",
            params![
                &key.radio_id[..],
                &key.conversation_id[..],
                REMOTE_NODE_ROLE_ROOM_SERVER
            ],
            |r| Ok((r.get(0)?, r.get(1)?)),
        ),
        _ => Ok(query_opt(
            conn,
            "SELECT channel_index, name, text_rules_override
             FROM channels
             WHERE radio_id = ?1 AND id = ?2 LIMIT 1;",
            params![&key.radio_id[..], &key.conversation_id[..]],
            |r| {
                Ok((
                    r.get::<_, u8>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<String>>(2)?,
                ))
            },
        )?
        .and_then(|(idx, name, ovr)| {
            (TextRulesKind::for_channel(idx, &name) == kind).then_some((name, ovr))
        })),
    }
}

fn table_for_kind(kind: TextRulesKind) -> (&'static str, StorageError) {
    match kind {
        TextRulesKind::DirectMessage => ("contacts", StorageError::ContactNotFound),
        TextRulesKind::Room => (
            "remote_node_sessions",
            StorageError::RemoteNodeSessionNotFound,
        ),
        _ => ("channels", StorageError::ChannelNotFound),
    }
}

impl SqliteStore {
    pub fn set_text_rules_override(
        &self,
        choice: TextRulesOverride,
        kind: TextRulesKind,
        key: TextRulesKey,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            if is_radio_erase_pending_tx(tx, &key.radio_id)?
                || query_device_opt(tx, "radio_id = ?1", &&key.radio_id[..])?.is_none()
            {
                return Err(StorageError::DeviceNotFound);
            }
            let (table, not_found) = table_for_kind(kind);
            if find_conversation_row_conn(tx, kind, key)?.is_none() {
                return Err(not_found);
            }
            let sql = format!("UPDATE {table} SET text_rules_override = ?2 WHERE id = ?1;");
            tx.execute(
                &sql,
                params![&key.conversation_id[..], override_to_db(choice)],
            )?;
            Ok(())
        })
    }

    pub fn admit_channel_text_rules(
        &self,
        input: &ChannelTextRulesInput<'_>,
        preference: Option<&TextRulesPreference>,
    ) -> Result<ChannelTextRulesDecision, StorageError> {
        let radio_id = input.radio_id;
        let channel_index = input.channel_index;
        let sender_timestamp = input.sender_timestamp;
        let wire_text_type = input.wire_text_type;
        let wire_text = input.wire_text;
        let field_sender = input.field_sender;
        let field_body = input.field_body;
        let arrived_at = input.arrived_at;
        let is_reaction = input.is_reaction;
        check_finite(arrived_at, "arrived_at")?;
        self.with_write_tx(|tx| {
            let row = query_opt(
                tx,
                "SELECT id, name, text_rules_override
                 FROM channels WHERE radio_id = ?1 AND channel_index = ?2 LIMIT 1;",
                params![&radio_id[..], channel_index],
                |r| {
                    Ok((
                        blob_uuid(r, 0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<String>>(2)?,
                    ))
                },
            )?;
            let (conv_id, channel_name, raw_override) = match row {
                Some((id, name, ovr)) => (Some(id), Some(name), parse_opt_override(ovr)),
                None => (None, None, TextRulesOverride::Inherit),
            };

            if has_recently_blocked_tx(
                tx,
                radio_id,
                conv_id,
                None,
                sender_timestamp,
                Some(wire_text_type),
                wire_text,
            )? {
                return Ok(ChannelTextRulesDecision::Suppressed { recorded: false });
            }

            let Some(pref) = preference else {
                return Ok(ChannelTextRulesDecision::Allowed);
            };
            if pref.rules().is_empty() {
                return Ok(ChannelTextRulesDecision::Allowed);
            }
            let kind =
                TextRulesKind::for_channel(channel_index, channel_name.as_deref().unwrap_or(""));
            let key = conv_id.map(|conversation_id| TextRulesKey {
                radio_id,
                conversation_id,
            });
            if !pref.effective(kind, key, raw_override) {
                return Ok(ChannelTextRulesDecision::Allowed);
            }

            let body_for_match = (!is_reaction).then_some(field_body);
            let Some(rule_match) = pref.first_match(body_for_match, field_sender) else {
                return Ok(ChannelTextRulesDecision::Allowed);
            };
            let recorded = if !is_reaction {
                let entry = RecentlyBlockedMessageDto {
                    id: new_uuid_v4()?,
                    radio_id,
                    conversation_id: conv_id,
                    sender_prefix: None,
                    sender_timestamp,
                    text_type_raw_value: Some(wire_text_type),
                    wire_text: wire_text.to_vec(),
                    arrived_at,
                    body: field_body.to_owned(),
                    sender: field_sender.map(str::to_owned),
                    conversation_name: channel_name,
                    radio_name: fetch_device_node_name_tx(tx, &radio_id)?,
                    rule_match: Some(rule_match),
                    contact_id: None,
                };
                record_recently_blocked_message_tx(tx, &entry)?
            } else {
                false
            };
            Ok(ChannelTextRulesDecision::Suppressed { recorded })
        })
    }
}

fn collect_non_erasing_radios(
    conn: &Connection,
) -> Result<(Vec<UuidBytes>, HashMap<UuidBytes, String>), StorageError> {
    let mut names_by_radio = HashMap::new();
    let mut ordered_radios = Vec::new();
    for (rid, name) in query_all(
        conn,
        "SELECT radio_id, node_name FROM radios ORDER BY last_connected DESC, device_id ASC;",
        [],
        |r| Ok((blob_uuid(r, 0)?, r.get::<_, String>(1)?)),
    )? {
        if !names_by_radio.contains_key(&rid) && !is_radio_erase_pending_tx(conn, &rid)? {
            names_by_radio.insert(rid, name);
            ordered_radios.push(rid);
        }
    }
    Ok((ordered_radios, names_by_radio))
}

fn query_text_rules_conversations_conn(
    conn: &Connection,
    ordered_radios: &[UuidBytes],
    names_by_radio: &HashMap<UuidBytes, String>,
    kind: Option<TextRulesKind>,
) -> Result<Vec<TextRulesConversation>, StorageError> {
    let mut out = Vec::new();
    let wants_channel = !matches!(
        kind,
        Some(TextRulesKind::DirectMessage | TextRulesKind::Room)
    );
    let wants_dm = kind.is_none() || kind == Some(TextRulesKind::DirectMessage);
    let wants_room = kind.is_none() || kind == Some(TextRulesKind::Room);

    for &rid in ordered_radios {
        let radio_name = names_by_radio.get(&rid).cloned().unwrap_or_default();
        let mut push = |conversation_id, c_kind, name, ovr: Option<String>| {
            out.push(TextRulesConversation {
                key: TextRulesKey {
                    radio_id: rid,
                    conversation_id,
                },
                kind: c_kind,
                name,
                radio_name: radio_name.clone(),
                text_rules_override: parse_opt_override(ovr),
            });
        };
        if wants_channel {
            for (idx, name, cid, ovr) in query_all(
                conn,
                "SELECT channel_index, name, id, text_rules_override FROM channels WHERE radio_id = ?1;",
                [&rid[..]],
                |r| {
                    Ok((
                        r.get::<_, u8>(0)?,
                        r.get::<_, String>(1)?,
                        blob_uuid(r, 2)?,
                        r.get::<_, Option<String>>(3)?,
                    ))
                },
            )? {
                let c_kind = TextRulesKind::for_channel(idx, &name);
                if kind.is_none() || kind == Some(c_kind) {
                    push(cid, c_kind, name, ovr);
                }
            }
        }
        if wants_dm {
            for (name, nick, cid, ovr) in query_all(
                conn,
                "SELECT name, nickname, id, text_rules_override
                 FROM contacts
                 WHERE radio_id = ?1 AND type_raw_value = ?2;",
                params![&rid[..], ContactType::Chat.as_byte()],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, Option<String>>(1)?,
                        blob_uuid(r, 2)?,
                        r.get::<_, Option<String>>(3)?,
                    ))
                },
            )? {
                push(
                    cid,
                    TextRulesKind::DirectMessage,
                    nick.filter(|n| !n.trim().is_empty()).unwrap_or(name),
                    ovr,
                );
            }
        }
        if wants_room {
            for (name, sid, ovr) in query_all(
                conn,
                "SELECT name, id, text_rules_override
                 FROM remote_node_sessions
                 WHERE radio_id = ?1 AND role_raw_value = ?2;",
                params![&rid[..], REMOTE_NODE_ROLE_ROOM_SERVER],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        blob_uuid(r, 1)?,
                        r.get::<_, Option<String>>(2)?,
                    ))
                },
            )? {
                push(sid, TextRulesKind::Room, name, ovr);
            }
        }
    }

    out.sort_by(|a, b| {
        a.name
            .to_lowercase()
            .cmp(&b.name.to_lowercase())
            .then_with(|| a.name.cmp(&b.name))
            .then_with(|| {
                a.radio_name
                    .to_lowercase()
                    .cmp(&b.radio_name.to_lowercase())
            })
            .then_with(|| a.radio_name.cmp(&b.radio_name))
    });
    Ok(out)
}

impl SqliteStore {
    pub fn text_rules_conversations(
        &self,
        kind: Option<TextRulesKind>,
    ) -> Result<Vec<TextRulesConversation>, StorageError> {
        self.with_read_tx(|tx| {
            let (ordered_radios, names_by_radio) = collect_non_erasing_radios(tx)?;
            query_text_rules_conversations_conn(tx, &ordered_radios, &names_by_radio, kind)
        })
    }
}

pub(crate) fn encode_rule_match_blob(
    rule_match: Option<&TextRuleMatch>,
) -> Result<Vec<u8>, StorageError> {
    match rule_match {
        Some(m) => Ok(serde_json::to_vec(m)?),
        None => Ok(Vec::new()),
    }
}

pub(crate) fn decode_rule_match_blob(raw: &[u8]) -> Option<TextRuleMatch> {
    if raw.is_empty() {
        return None;
    }
    serde_json::from_slice(raw).ok()
}

pub const RECENTLY_BLOCKED_RETENTION_LIMIT: usize = 100;
const RECENTLY_BLOCKED_PREFIX_LEN: usize = 6;

fn map_recently_blocked_row(row: &Row<'_>) -> Result<RecentlyBlockedMessageDto, StorageError> {
    let raw_match: Vec<u8> = row.get(12)?;
    crate::db::row_dto!(row => RecentlyBlockedMessageDto {
        id: u 0, radio_id: u 1, conversation_id: ou 2, sender_prefix: g 3,
        sender_timestamp: g 4, text_type_raw_value: g 5, wire_text: g 6, arrived_at: g 7,
        body: g 8, sender: g 9, conversation_name: g 10, radio_name: g 11,
        rule_match = decode_rule_match_blob(&raw_match),
        contact_id: ou 13,
    })
}

pub(crate) fn delete_outgoing_reactions_cascade_tx(
    tx: &Transaction<'_>,
    seed_target_ids: &[UuidBytes],
) -> Result<usize, StorageError> {
    let mut stack = seed_target_ids.to_vec();
    let mut visited = BTreeSet::new();
    let mut deleted = 0usize;
    while let Some(target_id) = stack.pop() {
        if !visited.insert(target_id) {
            continue;
        }
        let child_ids = query_all(
            tx,
            "SELECT id FROM messages WHERE reaction_target_message_id = ?1;",
            [&target_id[..]],
            |r| Ok(blob_uuid(r, 0)?),
        )?;
        for child_id in child_ids {
            stack.push(child_id);
            deleted += tx.execute("DELETE FROM messages WHERE id = ?1;", [&child_id[..]])?;
        }
    }
    Ok(deleted)
}

impl SqliteStore {
    pub fn save_blocked_channel_sender(
        &self,
        dto: &BlockedChannelSenderDto,
    ) -> Result<(), StorageError> {
        check_finite(dto.date_blocked, "date_blocked")?;
        let _ = self.exec_write(
            "INSERT INTO blocked_channel_senders (id, name, radio_id, date_blocked)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(radio_id, name) DO UPDATE SET date_blocked = excluded.date_blocked;",
            params![&dto.id[..], &dto.name, &dto.radio_id[..], dto.date_blocked],
        )?;
        Ok(())
    }

    pub fn delete_blocked_channel_sender(
        &self,
        radio_id: UuidBytes,
        name: &str,
    ) -> Result<(), StorageError> {
        let _ = self.exec_write(
            "DELETE FROM blocked_channel_senders WHERE radio_id = ?1 AND name = ?2;",
            params![&radio_id[..], name],
        )?;
        Ok(())
    }

    pub fn fetch_blocked_channel_senders(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<BlockedChannelSenderDto>, StorageError> {
        let sql = format!(
            "SELECT {BLOCKED_SENDER_SELECT_COLS} FROM blocked_channel_senders WHERE radio_id = ?1 ORDER BY date_blocked DESC;"
        );
        self.with_read(|conn| query_all(conn, &sql, [&radio_id[..]], map_blocked_sender_row))
    }

    pub fn delete_channel_messages_from_sender(
        &self,
        radio_id: UuidBytes,
        sender_name: &str,
    ) -> Result<usize, StorageError> {
        self.with_write_tx(|tx| {
            let target_ids = query_all(
                tx,
                "SELECT id FROM messages WHERE radio_id = ?1 AND sender_node_name = ?2 AND channel_index IS NOT NULL;",
                params![&radio_id[..], sender_name],
                |r| Ok(blob_uuid(r, 0)?),
            )?;
            if target_ids.is_empty() {
                return Ok(0);
            }
            let _ = delete_outgoing_reactions_cascade_tx(tx, &target_ids)?;
            Ok(tx.execute(
                "DELETE FROM messages WHERE radio_id = ?1 AND sender_node_name = ?2 AND channel_index IS NOT NULL;",
                params![&radio_id[..], sender_name],
            )?)
        })
    }

    pub fn recently_blocked_messages(
        &self,
    ) -> Result<Vec<RecentlyBlockedMessageDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT id, radio_id, conversation_id, sender_prefix, sender_timestamp, text_type_raw_value, wire_text, arrived_at, body, sender, conversation_name, radio_name, match_data, contact_id FROM recently_blocked_messages ORDER BY arrived_at DESC, id DESC;",
                [],
                map_recently_blocked_row,
            )
        })
    }

    pub fn has_recently_blocked_messages(
        &self,
        radio_id: UuidBytes,
        conversation_id: UuidBytes,
    ) -> Result<bool, StorageError> {
        self.with_read(|conn| {
            query_exists(
                conn,
                "SELECT EXISTS(SELECT 1 FROM recently_blocked_messages WHERE radio_id = ?1 AND conversation_id = ?2);",
                params![&radio_id[..], &conversation_id[..]],
            )
        })
    }

    pub fn has_recently_blocked_identity(
        &self,
        radio_id: UuidBytes,
        conversation_id: Option<UuidBytes>,
        sender_prefix: Option<&[u8]>,
        sender_timestamp: u32,
        text_type_raw_value: Option<u8>,
        wire_text: &[u8],
    ) -> Result<bool, StorageError> {
        self.with_read(|conn| {
            has_recently_blocked_tx(
                conn,
                radio_id,
                conversation_id,
                sender_prefix,
                sender_timestamp,
                text_type_raw_value,
                wire_text,
            )
        })
    }

    pub fn record_recently_blocked_message(
        &self,
        entry: &RecentlyBlockedMessageDto,
    ) -> Result<bool, StorageError> {
        check_finite(entry.arrived_at, "arrived_at")?;
        self.with_write_tx(|tx| record_recently_blocked_message_tx(tx, entry))
    }

    pub fn record_recently_blocked_message_checked(
        &self,
        entry: &RecentlyBlockedMessageDto,
    ) -> Result<bool, StorageError> {
        check_finite(entry.arrived_at, "arrived_at")?;
        self.with_write_tx(|tx| {
            if is_radio_erase_pending_tx(tx, &entry.radio_id)?
                || query_device_opt(tx, "radio_id = ?1", &&entry.radio_id[..])?.is_none()
            {
                return Ok(false);
            }
            if let Some(conv_id) = entry.conversation_id {
                let exists = query_exists(
                    tx,
                    "SELECT EXISTS(
                        SELECT 1 FROM contacts WHERE radio_id = ?1 AND id = ?2
                        UNION ALL
                        SELECT 1 FROM channels WHERE radio_id = ?1 AND id = ?2
                        UNION ALL
                        SELECT 1 FROM remote_node_sessions WHERE radio_id = ?1 AND id = ?2
                    );",
                    params![&entry.radio_id[..], &conv_id[..]],
                )?;
                if !exists {
                    return Ok(false);
                }
            }
            record_recently_blocked_message_tx(tx, entry)
        })
    }
}

pub(crate) fn fetch_device_node_name_tx(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
) -> Result<Option<String>, StorageError> {
    Ok(tx
        .query_row(
            "SELECT node_name FROM radios WHERE radio_id = ?1;",
            [&radio_id[..]],
            |r| r.get(0),
        )
        .optional()?)
}

pub(crate) fn has_recently_blocked_tx(
    conn: &rusqlite::Connection,
    radio_id: UuidBytes,
    conversation_id: Option<UuidBytes>,
    sender_prefix: Option<&[u8]>,
    sender_timestamp: u32,
    text_type: Option<u8>,
    wire_text: &[u8],
) -> Result<bool, StorageError> {
    query_exists(
        conn,
        "SELECT EXISTS(SELECT 1 FROM recently_blocked_messages WHERE radio_id = ?1 AND conversation_id IS ?2 AND sender_prefix IS ?3 AND sender_timestamp = ?4 AND text_type_raw_value IS ?5 AND wire_text = ?6);",
        params![
            &radio_id[..],
            conversation_id.as_ref().map(|b| &b[..]),
            sender_prefix,
            sender_timestamp,
            text_type,
            wire_text,
        ],
    )
}

macro_rules! recently_blocked_params {
    ($e:expr, $match_blob:expr) => {
        params![
            &$e.id[..],
            &$e.radio_id[..],
            $e.conversation_id.as_ref().map(|b| &b[..]),
            $e.sender_prefix.as_deref(),
            $e.sender_timestamp,
            $e.text_type_raw_value,
            &$e.wire_text,
            $e.arrived_at,
            &$e.body,
            $e.sender.as_deref(),
            $e.conversation_name.as_deref(),
            $e.radio_name.as_deref(),
            $match_blob,
            $e.contact_id.as_ref().map(|b| &b[..]),
        ]
    };
}
#[cfg(feature = "apple-swiftdata-migration")]
pub(crate) use recently_blocked_params;

pub(crate) fn record_recently_blocked_message_tx(
    tx: &Transaction<'_>,
    entry: &RecentlyBlockedMessageDto,
) -> Result<bool, StorageError> {
    if has_recently_blocked_tx(
        tx,
        entry.radio_id,
        entry.conversation_id,
        entry.sender_prefix.as_deref(),
        entry.sender_timestamp,
        entry.text_type_raw_value,
        &entry.wire_text,
    )? {
        return Ok(false);
    }
    let match_blob = encode_rule_match_blob(entry.rule_match.as_ref())?;
    tx.execute(
        "INSERT INTO recently_blocked_messages (id, radio_id, conversation_id, sender_prefix, sender_timestamp, text_type_raw_value, wire_text, arrived_at, body, sender, conversation_name, radio_name, match_data, contact_id) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14);",
        recently_blocked_params!(entry, &match_blob),
    )?;
    tx.execute(
        "DELETE FROM recently_blocked_messages WHERE id NOT IN (SELECT id FROM recently_blocked_messages ORDER BY arrived_at DESC, id DESC LIMIT ?1);",
        [RECENTLY_BLOCKED_RETENTION_LIMIT as i64],
    )?;
    Ok(true)
}

pub(crate) fn bind_recently_blocked_contacts_tx(
    tx: &Transaction<'_>,
    radios: &HashSet<UuidBytes>,
) -> Result<(), StorageError> {
    let mut q_unbound = tx.prepare("SELECT id, sender_prefix FROM main.recently_blocked_messages WHERE radio_id = ?1 AND conversation_id IS NULL AND contact_id IS NULL AND sender_prefix IS NOT NULL;")?;
    let mut q_contacts =
        tx.prepare("SELECT id, public_key FROM main.contacts WHERE radio_id = ?1;")?;
    let mut upd =
        tx.prepare("UPDATE main.recently_blocked_messages SET contact_id = ?2 WHERE id = ?1;")?;
    for rid in radios {
        let mut unbound = Vec::new();
        {
            let mut rows = q_unbound.query([&rid[..]])?;
            while let Some(r) = rows.next()? {
                unbound.push((blob_uuid(r, 0)?, r.get::<_, Vec<u8>>(1)?));
            }
        }
        if unbound.is_empty() {
            continue;
        }
        let mut by_prefix: HashMap<Vec<u8>, Option<UuidBytes>> = HashMap::new();
        {
            let mut rows = q_contacts.query([&rid[..]])?;
            while let Some(r) = rows.next()? {
                let cid = blob_uuid(r, 0)?;
                let pk: Vec<u8> = r.get(1)?;
                let prefix = pk
                    .get(..RECENTLY_BLOCKED_PREFIX_LEN.min(pk.len()))
                    .unwrap_or(&[])
                    .to_vec();
                by_prefix
                    .entry(prefix)
                    .and_modify(|s| *s = None)
                    .or_insert(Some(cid));
            }
        }
        for (row_id, prefix) in unbound {
            if let Some(Some(cid)) = by_prefix.get(&prefix) {
                upd.execute(params![&row_id[..], &cid[..]])?;
            }
        }
    }
    Ok(())
}
