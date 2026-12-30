use crate::backup::dto::BlockedChannelSenderDto;
use crate::channel_slots::ChannelKind;
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::codec::uuid_v5::derive_blocked_channel_sender_id;
use crate::db::{SqliteStore, SyncEntityKind, query_all, query_exists, query_opt};
use crate::error::StorageError;
use crate::store::{
    RecentlyBlockedMessageDto, TextRule, TextRuleLookIn, TextRuleMatch, TextRuleMatchKind,
    TextRulesConversation, TextRulesKey, TextRulesKind, TextRulesPreference, TextRulesSelection,
    blob_uuid,
    sync_meta::{
        clear_tombstone_tx, is_tombstoned_conn, mark_sync_dirty_tx, record_tombstone_tx,
        wall_clock_now_ms,
    },
};
use meshcore::ContactType;
use rusqlite::{Connection, OptionalExtension, Row, Transaction, params};
use std::collections::{BTreeMap, BTreeSet, HashMap};

pub(crate) const BLOCKED_SENDER_SELECT_COLS: &str = "id, radio_id, name, blocked_at_ms";

pub(crate) fn map_blocked_sender_row(r: &Row<'_>) -> Result<BlockedChannelSenderDto, StorageError> {
    Ok(BlockedChannelSenderDto {
        id: blob_uuid(r, 0)?,
        radio_id: blob_uuid(r, 1)?,
        name: r.get(2)?,
        blocked_at_ms: r.get(3)?,
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChannelTextRulesDecision {
    Allowed,
    Suppressed { recorded: bool },
}

pub struct ChannelIdTextRulesInput<'a> {
    pub radio_id: UuidBytes,
    pub channel_id: UuidBytes,
    pub sender_timestamp: u32,
    pub wire_text_type: u8,
    pub wire_text: &'a [u8],
    pub field_sender: Option<&'a str>,
    pub field_body: &'a str,
    pub arrived_at_ms: i64,
    pub is_reaction: bool,
}

impl SqliteStore {
    pub fn admit_channel_text_rules_by_id(
        &self,
        input: &ChannelIdTextRulesInput<'_>,
        preference: Option<&TextRulesPreference>,
    ) -> Result<ChannelTextRulesDecision, StorageError> {
        self.with_write_tx(|tx| {
            let row = query_opt(
                tx,
                "SELECT id, name, kind FROM channels WHERE id = ?1 AND radio_id = ?2 LIMIT 1;",
                params![&input.channel_id[..], &input.radio_id[..]],
                |r| {
                    let kind_raw: String = r.get(2)?;
                    Ok((
                        blob_uuid(r, 0)?,
                        r.get::<_, String>(1)?,
                        ChannelKind::from_sql_str(&kind_raw)?,
                    ))
                },
            )?;
            let Some((conv_id, channel_name, ch_kind)) = row else {
                return Err(StorageError::ChannelNotFound);
            };
            if has_recently_blocked_tx(
                tx,
                input.radio_id,
                Some(conv_id),
                None,
                input.sender_timestamp,
                Some(input.wire_text_type),
                input.wire_text,
            )? {
                return Ok(ChannelTextRulesDecision::Suppressed { recorded: false });
            }
            let kind = TextRulesKind::from_channel_kind(ch_kind);
            if let Some(recorded) = evaluate_and_record_text_rule_tx(
                tx,
                preference,
                TextRuleEvaluation {
                    radio_id: input.radio_id,
                    kind,
                    conversation_id: Some(conv_id),
                    recorded_conversation_id: Some(conv_id),
                    sender_prefix: None,
                    sender_timestamp: input.sender_timestamp,
                    wire_text_type: input.wire_text_type,
                    wire_text: input.wire_text,
                    arrived_at_ms: input.arrived_at_ms,
                    body: input.field_body,
                    conversation_name: Some(channel_name),
                    is_reaction: input.is_reaction,
                },
                |_| {
                    let s = input.field_sender.map(str::to_owned);
                    Ok((s.clone(), s, None))
                },
            )? {
                return Ok(ChannelTextRulesDecision::Suppressed { recorded });
            }
            Ok(ChannelTextRulesDecision::Allowed)
        })
    }
}

struct RadioTextRuleMeta {
    name: String,
    vcontact_pk: Option<[u8; 32]>,
}

fn collect_radios(
    conn: &Connection,
) -> Result<(Vec<UuidBytes>, HashMap<UuidBytes, RadioTextRuleMeta>), StorageError> {
    let mut meta_by_radio = HashMap::new();
    let mut ordered_radios = Vec::new();
    for (rid, name, pk) in query_all(
        conn,
        "SELECT r.radio_id, r.node_name, r.public_key
         FROM radios r
         LEFT JOIN local_radio_state s ON s.radio_id = r.radio_id
         ORDER BY COALESCE(s.last_connected_ms, 0) DESC, r.radio_id ASC;",
        [],
        |r| {
            Ok((
                blob_uuid(r, 0)?,
                r.get::<_, String>(1)?,
                r.get::<_, Vec<u8>>(2)?,
            ))
        },
    )? {
        if let std::collections::hash_map::Entry::Vacant(e) = meta_by_radio.entry(rid) {
            e.insert(RadioTextRuleMeta {
                name,
                vcontact_pk: mc1_codecs::zc_vcontact_public_key(&pk),
            });
            ordered_radios.push(rid);
        }
    }
    Ok((ordered_radios, meta_by_radio))
}

fn query_text_rules_conversations_conn(
    conn: &Connection,
    ordered_radios: &[UuidBytes],
    meta_by_radio: &HashMap<UuidBytes, RadioTextRuleMeta>,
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
        let radio_meta = meta_by_radio.get(&rid);
        let radio_name = radio_meta.map(|m| m.name.clone()).unwrap_or_default();
        let vcontact_pk = radio_meta.and_then(|m| m.vcontact_pk);
        let mut push = |conversation_id, c_kind, name| {
            out.push(TextRulesConversation {
                key: TextRulesKey {
                    radio_id: rid,
                    conversation_id,
                },
                kind: c_kind,
                name,
                radio_name: radio_name.clone(),
            });
        };
        if wants_channel {
            for (ch_kind, name, cid) in query_all(
                conn,
                "SELECT kind, name, id FROM channels WHERE radio_id = ?1;",
                [&rid[..]],
                |r| {
                    let kind_raw: String = r.get(0)?;
                    Ok((
                        ChannelKind::from_sql_str(&kind_raw)?,
                        r.get::<_, String>(1)?,
                        blob_uuid(r, 2)?,
                    ))
                },
            )? {
                let c_kind = TextRulesKind::from_channel_kind(ch_kind);
                if kind.is_none() || kind == Some(c_kind) {
                    push(cid, c_kind, name);
                }
            }
        }
        if wants_dm {
            for (name, nick, cid, pk) in query_all(
                conn,
                "SELECT name, nickname, id, public_key
                 FROM contacts
                 WHERE radio_id = ?1 AND type_raw_value = ?2;",
                params![&rid[..], ContactType::Chat.as_byte()],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, Option<String>>(1)?,
                        blob_uuid(r, 2)?,
                        r.get::<_, Vec<u8>>(3)?,
                    ))
                },
            )? {
                if vcontact_pk.is_some_and(|vpk| pk.as_slice() == vpk.as_slice()) {
                    continue;
                }
                push(
                    cid,
                    TextRulesKind::DirectMessage,
                    nick.filter(|n| !n.trim().is_empty()).unwrap_or(name),
                );
            }
        }
        if wants_room {
            for (name, sid) in query_all(
                conn,
                "SELECT name, id
                 FROM room_memberships
                 WHERE radio_id = ?1;",
                [&rid[..]],
                |r| Ok((r.get::<_, String>(0)?, blob_uuid(r, 1)?)),
            )? {
                push(sid, TextRulesKind::Room, name);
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
            let (ordered_radios, names_by_radio) = collect_radios(tx)?;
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

fn map_recently_blocked_row(row: &Row<'_>) -> Result<RecentlyBlockedMessageDto, StorageError> {
    let raw_match: Vec<u8> = row.get(12)?;
    crate::db::row_dto!(row => RecentlyBlockedMessageDto {
        id: u 0, radio_id: u 1, conversation_id: ou 2, sender_prefix: g 3,
        sender_timestamp: g 4, text_type_raw_value: g 5, wire_text: g 6, arrived_at_ms: g 7,
        body: g 8, sender: g 9, conversation_name: g 10, radio_name: g 11,
        rule_match = decode_rule_match_blob(&raw_match),
        contact_id: ou 13,
    })
}

const TEXT_RULES_SELECTION_META_PREFIX: &str = "text_rules_selection.";

fn selection_meta_key(kind: TextRulesKind) -> String {
    format!("{TEXT_RULES_SELECTION_META_PREFIX}{}", kind.as_sql_str())
}

const fn default_selection_mode(kind: TextRulesKind) -> &'static str {
    match kind {
        TextRulesKind::PublicChannel | TextRulesKind::HashtagChannel => "all",
        TextRulesKind::PrivateChannel | TextRulesKind::DirectMessage | TextRulesKind::Room => "off",
    }
}

const fn sync_kind_for_text_rules_kind(kind: TextRulesKind) -> SyncEntityKind {
    match kind {
        TextRulesKind::PublicChannel
        | TextRulesKind::HashtagChannel
        | TextRulesKind::PrivateChannel => SyncEntityKind::Channels,
        TextRulesKind::DirectMessage => SyncEntityKind::Contacts,
        TextRulesKind::Room => SyncEntityKind::RoomMemberships,
    }
}

fn parse_selection_mode(raw: &str) -> Result<String, StorageError> {
    let parsed = serde_json::from_str::<String>(raw).unwrap_or_else(|_| raw.trim().to_owned());
    match parsed.as_str() {
        "off" | "all" | "fixed" => Ok(parsed),
        _ => Err(StorageError::InvalidData(
            "unknown text_rules selection mode",
        )),
    }
}

fn map_text_rule_row(row: &Row<'_>) -> Result<TextRule, StorageError> {
    let look_in_raw: String = row.get(2)?;
    let match_kind_raw: String = row.get(3)?;
    Ok(TextRule {
        id: blob_uuid(row, 0)?,
        phrase: row.get(1)?,
        look_in: TextRuleLookIn::from_sql_str(&look_in_raw)
            .ok_or(StorageError::InvalidData("unknown text_rule look_in"))?,
        match_kind: TextRuleMatchKind::from_sql_str(&match_kind_raw)
            .ok_or(StorageError::InvalidData("unknown text_rule match_kind"))?,
    })
}

pub(crate) fn replace_text_rules_tx(
    tx: &Transaction<'_>,
    rules: &[TextRule],
) -> Result<(), StorageError> {
    let mut seen = BTreeSet::new();
    let mut surviving = Vec::with_capacity(rules.len());
    for rule in rules {
        if rule.phrase.trim().is_empty() || !seen.insert(rule.id) {
            continue;
        }
        let sort_order = surviving.len() as i64;
        surviving.push((rule, sort_order));
    }

    let existing_rows = query_all(
        tx,
        "SELECT id, phrase, look_in, match_kind, sort_order, updated_at_ms FROM text_rules;",
        [],
        |r| {
            Ok((
                blob_uuid(r, 0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, i64>(4)?,
                r.get::<_, i64>(5)?,
            ))
        },
    )?;

    let now_ms = wall_clock_now_ms();
    let mut existing_by_id = HashMap::with_capacity(existing_rows.len());
    let mut del_stmt = tx.prepare("DELETE FROM text_rules WHERE id = ?1;")?;
    for (old_id, phrase, look_in, match_kind, sort_order, updated_at_ms) in existing_rows {
        if !seen.contains(&old_id) {
            del_stmt.execute([&old_id[..]])?;
            record_tombstone_tx(tx, SyncEntityKind::TextRules, &old_id, None, now_ms)?;
        } else {
            existing_by_id.insert(
                old_id,
                (phrase, look_in, match_kind, sort_order, updated_at_ms),
            );
        }
    }
    drop(del_stmt);

    let mut upsert_stmt = tx.prepare(
        "INSERT INTO text_rules (id, phrase, look_in, match_kind, sort_order, updated_at_ms)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6)
         ON CONFLICT(id) DO UPDATE SET
             phrase = excluded.phrase,
             look_in = excluded.look_in,
             match_kind = excluded.match_kind,
             sort_order = excluded.sort_order,
             updated_at_ms = excluded.updated_at_ms;",
    )?;
    for (rule, sort_order) in surviving {
        let look_in_sql = rule.look_in.as_sql_str();
        let match_kind_sql = rule.match_kind.as_sql_str();
        let unchanged = existing_by_id.get(&rule.id).is_some_and(
            |(phrase, look_in, match_kind, cur_order, updated_at_ms)| {
                *updated_at_ms > 0
                    && phrase == &rule.phrase
                    && look_in == look_in_sql
                    && match_kind == match_kind_sql
                    && *cur_order == sort_order
            },
        ) && !is_tombstoned_conn(tx, SyncEntityKind::TextRules, &rule.id)?;
        if unchanged {
            continue;
        }
        upsert_stmt.execute(params![
            &rule.id[..],
            &rule.phrase,
            look_in_sql,
            match_kind_sql,
            sort_order,
            now_ms,
        ])?;
        clear_tombstone_tx(tx, SyncEntityKind::TextRules, &rule.id)?;
        mark_sync_dirty_tx(tx, SyncEntityKind::TextRules, &rule.id)?;
    }
    Ok(())
}

fn fetch_existing_overrides_conn(
    conn: &Connection,
    kind: TextRulesKind,
) -> Result<Vec<(TextRulesKey, String)>, StorageError> {
    let sql = match kind {
        TextRulesKind::PublicChannel => {
            "SELECT radio_id, id, text_rules_override FROM channels WHERE kind = 'public' AND text_rules_override IS NOT NULL;"
        }
        TextRulesKind::HashtagChannel => {
            "SELECT radio_id, id, text_rules_override FROM channels WHERE kind = 'hashtag' AND text_rules_override IS NOT NULL;"
        }
        TextRulesKind::PrivateChannel => {
            "SELECT radio_id, id, text_rules_override FROM channels WHERE kind = 'private' AND text_rules_override IS NOT NULL;"
        }
        TextRulesKind::DirectMessage => {
            "SELECT radio_id, id, text_rules_override FROM contacts WHERE text_rules_override IS NOT NULL;"
        }
        TextRulesKind::Room => {
            "SELECT radio_id, id, text_rules_override FROM room_memberships WHERE text_rules_override IS NOT NULL;"
        }
    };
    query_all(conn, sql, [], |r| {
        Ok((
            TextRulesKey {
                radio_id: blob_uuid(r, 0)?,
                conversation_id: blob_uuid(r, 1)?,
            },
            r.get::<_, String>(2)?,
        ))
    })
}

fn update_conversation_override_tx(
    tx: &Transaction<'_>,
    kind: TextRulesKind,
    key: TextRulesKey,
    raw: Option<&str>,
    now_ms: i64,
) -> Result<bool, StorageError> {
    let changed = match kind {
        TextRulesKind::PublicChannel => tx.execute(
            "UPDATE channels SET text_rules_override = ?3, user_updated_at_ms = ?4 WHERE id = ?1 AND radio_id = ?2 AND kind = 'public';",
            params![&key.conversation_id[..], &key.radio_id[..], raw, now_ms],
        )?,
        TextRulesKind::HashtagChannel => tx.execute(
            "UPDATE channels SET text_rules_override = ?3, user_updated_at_ms = ?4 WHERE id = ?1 AND radio_id = ?2 AND kind = 'hashtag';",
            params![&key.conversation_id[..], &key.radio_id[..], raw, now_ms],
        )?,
        TextRulesKind::PrivateChannel => tx.execute(
            "UPDATE channels SET text_rules_override = ?3, user_updated_at_ms = ?4 WHERE id = ?1 AND radio_id = ?2 AND kind = 'private';",
            params![&key.conversation_id[..], &key.radio_id[..], raw, now_ms],
        )?,
        TextRulesKind::DirectMessage => tx.execute(
            "UPDATE contacts SET text_rules_override = ?3, user_updated_at_ms = ?4 WHERE id = ?1 AND radio_id = ?2;",
            params![&key.conversation_id[..], &key.radio_id[..], raw, now_ms],
        )?,
        TextRulesKind::Room => tx.execute(
            "UPDATE room_memberships SET text_rules_override = ?3, user_updated_at_ms = ?4 WHERE id = ?1 AND radio_id = ?2;",
            params![&key.conversation_id[..], &key.radio_id[..], raw, now_ms],
        )?,
    };
    if changed > 0 {
        mark_sync_dirty_tx(
            tx,
            sync_kind_for_text_rules_kind(kind),
            &key.conversation_id,
        )?;
    }
    Ok(changed > 0)
}

pub(crate) fn set_text_rules_selection_tx(
    tx: &Transaction<'_>,
    kind: TextRulesKind,
    selection: &TextRulesSelection,
) -> Result<(), StorageError> {
    let mode = match selection {
        TextRulesSelection::Off => "off",
        TextRulesSelection::All => "all",
        TextRulesSelection::Fixed(_) => "fixed",
    };
    let meta_key = selection_meta_key(kind);
    let value_json = serde_json::to_string(mode)?;
    let now_ms = wall_clock_now_ms();
    tx.execute(
        "INSERT INTO user_preferences (key, value_json, updated_at_ms)
         VALUES (?1, ?2, ?3)
         ON CONFLICT(key) DO UPDATE SET
             value_json = excluded.value_json,
             updated_at_ms = excluded.updated_at_ms;",
        params![&meta_key, &value_json, now_ms],
    )?;
    tx.execute("DELETE FROM store_meta WHERE key = ?1;", [&meta_key])?;

    let existing = fetch_existing_overrides_conn(tx, kind)?;
    match selection {
        TextRulesSelection::Off | TextRulesSelection::All => {
            for (key, _) in existing {
                update_conversation_override_tx(tx, kind, key, None, now_ms)?;
            }
        }
        TextRulesSelection::Fixed(keys) => {
            let mut already_on = BTreeSet::new();
            for (key, cur_override) in existing {
                if keys.contains(&key) && cur_override == "on" {
                    already_on.insert(key);
                } else if !keys.contains(&key) {
                    update_conversation_override_tx(tx, kind, key, None, now_ms)?;
                }
            }
            for &key in keys {
                if !already_on.contains(&key) {
                    update_conversation_override_tx(tx, kind, key, Some("on"), now_ms)?;
                }
            }
        }
    }
    Ok(())
}

fn fetch_override_keys_conn(
    conn: &Connection,
    kind: TextRulesKind,
    override_val: &str,
) -> Result<BTreeSet<TextRulesKey>, StorageError> {
    let sql = match kind {
        TextRulesKind::PublicChannel => {
            "SELECT radio_id, id FROM channels WHERE kind = 'public' AND text_rules_override = ?1;"
        }
        TextRulesKind::HashtagChannel => {
            "SELECT radio_id, id FROM channels WHERE kind = 'hashtag' AND text_rules_override = ?1;"
        }
        TextRulesKind::PrivateChannel => {
            "SELECT radio_id, id FROM channels WHERE kind = 'private' AND text_rules_override = ?1;"
        }
        TextRulesKind::DirectMessage => {
            "SELECT radio_id, id FROM contacts WHERE text_rules_override = ?1;"
        }
        TextRulesKind::Room => {
            "SELECT radio_id, id FROM room_memberships WHERE text_rules_override = ?1;"
        }
    };
    let rows = query_all(conn, sql, [override_val], |r| {
        Ok(TextRulesKey {
            radio_id: blob_uuid(r, 0)?,
            conversation_id: blob_uuid(r, 1)?,
        })
    })?;
    Ok(rows.into_iter().collect())
}

fn fetch_non_off_keys_conn(
    conn: &Connection,
    kind: TextRulesKind,
) -> Result<BTreeSet<TextRulesKey>, StorageError> {
    let sql = match kind {
        TextRulesKind::PublicChannel => {
            "SELECT radio_id, id FROM channels WHERE kind = 'public' AND (text_rules_override IS NULL OR text_rules_override != 'off');"
        }
        TextRulesKind::HashtagChannel => {
            "SELECT radio_id, id FROM channels WHERE kind = 'hashtag' AND (text_rules_override IS NULL OR text_rules_override != 'off');"
        }
        TextRulesKind::PrivateChannel => {
            "SELECT radio_id, id FROM channels WHERE kind = 'private' AND (text_rules_override IS NULL OR text_rules_override != 'off');"
        }
        TextRulesKind::DirectMessage => {
            "SELECT radio_id, id FROM contacts WHERE text_rules_override IS NULL OR text_rules_override != 'off';"
        }
        TextRulesKind::Room => {
            "SELECT radio_id, id FROM room_memberships WHERE text_rules_override IS NULL OR text_rules_override != 'off';"
        }
    };
    let rows = query_all(conn, sql, [], |r| {
        Ok(TextRulesKey {
            radio_id: blob_uuid(r, 0)?,
            conversation_id: blob_uuid(r, 1)?,
        })
    })?;
    Ok(rows.into_iter().collect())
}

impl SqliteStore {
    pub fn fetch_text_rules(&self) -> Result<Vec<TextRule>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT id, phrase, look_in, match_kind FROM text_rules ORDER BY sort_order ASC, id ASC;",
                [],
                map_text_rule_row,
            )
        })
    }

    pub fn upsert_text_rule(&self, rule: &TextRule) -> Result<bool, StorageError> {
        if rule.phrase.trim().is_empty() {
            return Ok(false);
        }
        self.with_write_tx(|tx| {
            let existing_order: Option<i64> = tx
                .query_row(
                    "SELECT sort_order FROM text_rules WHERE id = ?1 LIMIT 1;",
                    [&rule.id[..]],
                    |r| r.get(0),
                )
                .optional()?;
            let sort_order = match existing_order {
                Some(order) => order,
                None => tx.query_row(
                    "SELECT COALESCE(MAX(sort_order) + 1, 0) FROM text_rules;",
                    [],
                    |r| r.get(0),
                )?,
            };
            let now_ms = wall_clock_now_ms();
            tx.execute(
                "INSERT INTO text_rules (id, phrase, look_in, match_kind, sort_order, updated_at_ms)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)
                 ON CONFLICT(id) DO UPDATE SET
                     phrase = excluded.phrase,
                     look_in = excluded.look_in,
                     match_kind = excluded.match_kind,
                     updated_at_ms = excluded.updated_at_ms;",
                params![
                    &rule.id[..],
                    &rule.phrase,
                    rule.look_in.as_sql_str(),
                    rule.match_kind.as_sql_str(),
                    sort_order,
                    now_ms,
                ],
            )?;
            clear_tombstone_tx(tx, SyncEntityKind::TextRules, &rule.id)?;
            mark_sync_dirty_tx(tx, SyncEntityKind::TextRules, &rule.id)?;
            Ok(true)
        })
    }

    pub fn delete_text_rule(&self, id: UuidBytes) -> Result<bool, StorageError> {
        self.with_write_tx(|tx| {
            let deleted = tx.execute("DELETE FROM text_rules WHERE id = ?1;", [&id[..]])? > 0;
            if deleted {
                record_tombstone_tx(
                    tx,
                    SyncEntityKind::TextRules,
                    &id,
                    None,
                    wall_clock_now_ms(),
                )?;
            }
            Ok(deleted)
        })
    }

    pub fn replace_text_rules(&self, rules: &[TextRule]) -> Result<(), StorageError> {
        self.with_write_tx(|tx| replace_text_rules_tx(tx, rules))
    }

    pub fn set_text_rules_selection(
        &self,
        kind: TextRulesKind,
        selection: &TextRulesSelection,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| set_text_rules_selection_tx(tx, kind, selection))
    }

    pub fn set_conversation_text_rules_override(
        &self,
        kind: TextRulesKind,
        key: TextRulesKey,
        enabled: Option<bool>,
    ) -> Result<bool, StorageError> {
        let raw = enabled.map(|on| if on { "on" } else { "off" });
        let now_ms = wall_clock_now_ms();
        self.with_write_tx(|tx| update_conversation_override_tx(tx, kind, key, raw, now_ms))
    }

    pub fn fetch_text_rules_preference(&self) -> Result<TextRulesPreference, StorageError> {
        self.with_read_tx(|tx| {
            let rules = query_all(
                tx,
                "SELECT id, phrase, look_in, match_kind FROM text_rules ORDER BY sort_order ASC, id ASC;",
                [],
                map_text_rule_row,
            )?;
            let mut selections = BTreeMap::new();
            for kind in TextRulesKind::ALL {
                let meta_key = selection_meta_key(kind);
                let raw_pref: Option<String> = tx
                    .query_row(
                        "SELECT value_json FROM user_preferences WHERE key = ?1 LIMIT 1;",
                        [&meta_key],
                        |r| r.get(0),
                    )
                    .optional()?;
                let raw_mode: Option<String> = match raw_pref {
                    Some(val) => Some(parse_selection_mode(&val)?),
                    None => tx
                        .query_row(
                            "SELECT value FROM store_meta WHERE key = ?1 LIMIT 1;",
                            [&meta_key],
                            |r| r.get::<_, String>(0),
                        )
                        .optional()?
                        .map(|val| parse_selection_mode(&val))
                        .transpose()?,
                };
                let effective_mode = raw_mode
                    .as_deref()
                    .unwrap_or_else(|| default_selection_mode(kind));
                let selection = match effective_mode {
                    "fixed" => TextRulesSelection::Fixed(fetch_override_keys_conn(tx, kind, "on")?),
                    "off" => {
                        let on_keys = fetch_override_keys_conn(tx, kind, "on")?;
                        if on_keys.is_empty() {
                            TextRulesSelection::Off
                        } else {
                            TextRulesSelection::Fixed(on_keys)
                        }
                    }
                    "all" => {
                        let off_keys = fetch_override_keys_conn(tx, kind, "off")?;
                        if off_keys.is_empty() {
                            TextRulesSelection::All
                        } else {
                            TextRulesSelection::Fixed(fetch_non_off_keys_conn(tx, kind)?)
                        }
                    }
                    _ => return Err(StorageError::InvalidData("unknown text_rules selection mode")),
                };
                selections.insert(kind, selection);
            }
            Ok(TextRulesPreference::new(selections, rules))
        })
    }

    pub fn save_text_rules_preference(
        &self,
        preference: &TextRulesPreference,
    ) -> Result<(), StorageError> {
        let normalized = preference.clone().normalized();
        self.with_write_tx(|tx| {
            replace_text_rules_tx(tx, normalized.rules())?;
            for kind in TextRulesKind::ALL {
                set_text_rules_selection_tx(tx, kind, normalized.selection(kind))?;
            }
            Ok(())
        })
    }

    pub fn save_blocked_channel_sender(
        &self,
        dto: &BlockedChannelSenderDto,
    ) -> Result<(), StorageError> {
        let id = derive_blocked_channel_sender_id(&dto.radio_id, &dto.name);
        self.with_write_tx(|tx| {
            let existing_id: Option<UuidBytes> = query_opt(
                tx,
                "SELECT id FROM blocked_channel_senders WHERE radio_id = ?1 AND name = ?2 LIMIT 1;",
                params![&dto.radio_id[..], &dto.name],
                |r| Ok(blob_uuid(r, 0)?),
            )?;
            if let Some(old_id) = existing_id
                && old_id != id
            {
                tx.execute(
                    "DELETE FROM blocked_channel_senders WHERE id = ?1;",
                    [&old_id[..]],
                )?;
                record_tombstone_tx(
                    tx,
                    SyncEntityKind::BlockedChannelSenders,
                    &old_id,
                    Some(&dto.radio_id),
                    wall_clock_now_ms(),
                )?;
            }
            tx.execute(
                "INSERT INTO blocked_channel_senders (id, name, radio_id, blocked_at_ms)
                 VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(id) DO UPDATE SET
                     name = excluded.name,
                     blocked_at_ms = excluded.blocked_at_ms;",
                params![&id[..], &dto.name, &dto.radio_id[..], dto.blocked_at_ms],
            )?;
            clear_tombstone_tx(tx, SyncEntityKind::BlockedChannelSenders, &id)?;
            mark_sync_dirty_tx(tx, SyncEntityKind::BlockedChannelSenders, &id)?;
            Ok(())
        })
    }

    pub fn delete_blocked_channel_sender(
        &self,
        radio_id: UuidBytes,
        name: &str,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            let existing_id: Option<UuidBytes> = query_opt(
                tx,
                "SELECT id FROM blocked_channel_senders WHERE radio_id = ?1 AND name = ?2 LIMIT 1;",
                params![&radio_id[..], name],
                |r| Ok(blob_uuid(r, 0)?),
            )?;
            if let Some(id) = existing_id {
                tx.execute(
                    "DELETE FROM blocked_channel_senders WHERE id = ?1;",
                    [&id[..]],
                )?;
                record_tombstone_tx(
                    tx,
                    SyncEntityKind::BlockedChannelSenders,
                    &id,
                    Some(&radio_id),
                    wall_clock_now_ms(),
                )?;
            }
            Ok(())
        })
    }

    pub fn fetch_blocked_channel_senders(
        &self,
        radio_id: UuidBytes,
    ) -> Result<Vec<BlockedChannelSenderDto>, StorageError> {
        let sql = format!(
            "SELECT {BLOCKED_SENDER_SELECT_COLS} FROM blocked_channel_senders WHERE radio_id = ?1 ORDER BY blocked_at_ms DESC;"
        );
        self.with_read(|conn| query_all(conn, &sql, [&radio_id[..]], map_blocked_sender_row))
    }

    pub fn delete_channel_messages_from_sender(
        &self,
        radio_id: UuidBytes,
        sender_name: &str,
    ) -> Result<usize, StorageError> {
        self.with_write_tx(|tx| {
            let target_rows = query_all(
                tx,
                "SELECT id, channel_id FROM messages WHERE radio_id = ?1 AND sender_node_name = ?2 AND channel_id IS NOT NULL;",
                params![&radio_id[..], sender_name],
                |r| Ok((blob_uuid(r, 0)?, blob_uuid(r, 1)?)),
            )?;
            if target_rows.is_empty() {
                return Ok(0);
            }
            let reaction_ids = query_all(
                tx,
                "SELECT r.id FROM reactions r
                 INNER JOIN messages m ON m.id = r.message_id
                 WHERE m.radio_id = ?1 AND m.sender_node_name = ?2 AND m.channel_id IS NOT NULL;",
                params![&radio_id[..], sender_name],
                |r| Ok(blob_uuid(r, 0)?),
            )?;
            let repeat_ids = query_all(
                tx,
                "SELECT mr.id FROM message_repeats mr
                 INNER JOIN messages m ON m.id = mr.message_id
                 WHERE m.radio_id = ?1 AND m.sender_node_name = ?2 AND m.channel_id IS NOT NULL;",
                params![&radio_id[..], sender_name],
                |r| Ok(blob_uuid(r, 0)?),
            )?;

            let deleted = tx.execute(
                "DELETE FROM messages WHERE radio_id = ?1 AND sender_node_name = ?2 AND channel_id IS NOT NULL;",
                params![&radio_id[..], sender_name],
            )?;

            let now_ms = wall_clock_now_ms();
            let mut affected_channels = BTreeSet::new();
            for (msg_id, ch_id) in &target_rows {
                record_tombstone_tx(tx, SyncEntityKind::Messages, msg_id, Some(&radio_id), now_ms)?;
                affected_channels.insert(*ch_id);
            }
            for reaction_id in &reaction_ids {
                record_tombstone_tx(
                    tx,
                    SyncEntityKind::Reactions,
                    reaction_id,
                    Some(&radio_id),
                    now_ms,
                )?;
            }
            for repeat_id in &repeat_ids {
                record_tombstone_tx(
                    tx,
                    SyncEntityKind::MessageRepeats,
                    repeat_id,
                    Some(&radio_id),
                    now_ms,
                )?;
            }
            for ch_id in affected_channels {
                crate::store::channels::recompute_channel_conversation_stats_tx(
                    tx, &radio_id, &ch_id,
                )?;
            }
            Ok(deleted)
        })
    }

    pub fn recently_blocked_messages(
        &self,
    ) -> Result<Vec<RecentlyBlockedMessageDto>, StorageError> {
        self.with_read(|conn| {
            query_all(
                conn,
                "SELECT id, radio_id, conversation_id, sender_prefix, sender_timestamp, text_type_raw_value, wire_text, arrived_at_ms, body, sender, conversation_name, radio_name, match_data, contact_id FROM local_recently_blocked_messages ORDER BY arrived_at_ms DESC, id DESC;",
                [],
                map_recently_blocked_row,
            )
        })
    }

    pub fn count_recently_blocked_messages(&self) -> Result<i64, StorageError> {
        self.with_read(|conn| {
            Ok(conn.query_row(
                "SELECT COUNT(*) FROM local_recently_blocked_messages;",
                [],
                |r| r.get(0),
            )?)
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
        "SELECT EXISTS(SELECT 1 FROM local_recently_blocked_messages WHERE radio_id = ?1 AND conversation_id IS ?2 AND sender_prefix IS ?3 AND sender_timestamp = ?4 AND text_type_raw_value IS ?5 AND wire_text = ?6);",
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
            $e.arrived_at_ms,
            &$e.body,
            $e.sender.as_deref(),
            $e.conversation_name.as_deref(),
            $e.radio_name.as_deref(),
            $match_blob,
            $e.contact_id.as_ref().map(|b| &b[..]),
        ]
    };
}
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
        "INSERT INTO local_recently_blocked_messages (id, radio_id, conversation_id, sender_prefix, sender_timestamp, text_type_raw_value, wire_text, arrived_at_ms, body, sender, conversation_name, radio_name, match_data, contact_id) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14);",
        recently_blocked_params!(entry, &match_blob),
    )?;
    tx.execute(
        "DELETE FROM local_recently_blocked_messages WHERE id NOT IN (SELECT id FROM local_recently_blocked_messages ORDER BY arrived_at_ms DESC, id DESC LIMIT ?1);",
        [RECENTLY_BLOCKED_RETENTION_LIMIT as i64],
    )?;
    Ok(true)
}

pub(crate) struct TextRuleEvaluation<'a> {
    pub radio_id: UuidBytes,
    pub kind: TextRulesKind,
    pub conversation_id: Option<UuidBytes>,
    pub recorded_conversation_id: Option<UuidBytes>,
    pub sender_prefix: Option<&'a [u8]>,
    pub sender_timestamp: u32,
    pub wire_text_type: u8,
    pub wire_text: &'a [u8],
    pub arrived_at_ms: i64,
    pub body: &'a str,
    pub conversation_name: Option<String>,
    pub is_reaction: bool,
}

pub(crate) fn evaluate_and_record_text_rule_tx(
    tx: &Transaction<'_>,
    preference: Option<&TextRulesPreference>,
    eval: TextRuleEvaluation<'_>,
    resolve_sender: impl FnOnce(
        &Transaction<'_>,
    ) -> Result<
        (Option<String>, Option<String>, Option<UuidBytes>),
        StorageError,
    >,
) -> Result<Option<bool>, StorageError> {
    let Some(pref) = preference.filter(|p| !p.rules().is_empty()) else {
        return Ok(None);
    };
    let key = eval.conversation_id.map(|conversation_id| TextRulesKey {
        radio_id: eval.radio_id,
        conversation_id,
    });
    if !pref.effective(eval.kind, key) {
        return Ok(None);
    }
    let (match_sender, display_sender, contact_id) = resolve_sender(tx)?;
    let body_for_match = (!eval.is_reaction).then_some(eval.body);
    let Some(rule_match) = pref.first_match(body_for_match, match_sender.as_deref()) else {
        return Ok(None);
    };
    let recorded = if !eval.is_reaction {
        let entry = RecentlyBlockedMessageDto {
            id: new_uuid_v4()?,
            radio_id: eval.radio_id,
            conversation_id: eval.recorded_conversation_id,
            sender_prefix: eval.sender_prefix.map(ToOwned::to_owned),
            sender_timestamp: eval.sender_timestamp,
            text_type_raw_value: Some(eval.wire_text_type),
            wire_text: eval.wire_text.to_vec(),
            arrived_at_ms: eval.arrived_at_ms,
            body: eval.body.to_owned(),
            sender: display_sender,
            conversation_name: eval.conversation_name,
            radio_name: fetch_device_node_name_tx(tx, &eval.radio_id)?,
            rule_match: Some(rule_match),
            contact_id,
        };
        record_recently_blocked_message_tx(tx, &entry)?
    } else {
        false
    };
    Ok(Some(recorded))
}
