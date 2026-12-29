use crate::codec::uuid_v4::UuidBytes;
use crate::db::{SqliteStore, blob_uuid, opt_blob_uuid, query_all, query_exists};
use crate::error::StorageError;
use crate::store::messages::MESSAGE_DIRECTION_OUTGOING;
use crate::store::rooms::REMOTE_NODE_ROLE_ROOM_SERVER;
use crate::store::{CHUNK_BIND_LIMIT, clamp_sql_limit};
use mc1_codecs::media::{is_mco_image_text, prose_excluding_sequences};
use meshcore::{ContactType, encode_hex_upper};
use rusqlite::{Connection, OptionalExtension, Row, params, types::Value};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};

pub const DEFAULT_SEARCH_LIMIT: usize = 200;
const MECP_LIM: usize = 200;
const SEARCH_SQL_SCAN_MULTIPLIER: usize = 8;
const MAX_SEARCH_SQL_SCAN_LIMIT: usize = 2_000;
const MCOLS: &str = "m.id, m.contact_id, m.channel_id, m.text, m.sort_date, m.timestamp, m.created_at, m.direction_raw_value, m.status, m.sender_node_name, m.reaction_target_message_id, m.searchable_text";
const RCOLS: &str = "rm.id, rm.session_id, rm.text, rm.author_name, rm.author_key_prefix, rm.timestamp, rm.created_at, rm.is_from_self, rm.searchable_text";
const M_ORD: &str = "ORDER BY m.sort_date DESC, m.timestamp DESC, m.created_at DESC, m.id DESC";
const R_ORD: &str = "ORDER BY rm.timestamp DESC, rm.created_at DESC, rm.id DESC";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum SearchConversationKind {
    Direct,
    Channel,
    Room,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ConversationSearchHit {
    pub id: UuidBytes,
    pub sort_date: f64,
    pub timestamp: u32,
    pub text: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct GlobalMessageSearchHit {
    pub id: UuidBytes,
    pub conversation_id: UuidBytes,
    pub conversation_kind: SearchConversationKind,
    pub conversation_title: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
    pub text: String,
    pub sort_date: f64,
    pub timestamp: u32,
}

type SortKey = (f64, u32, f64);

struct RawRow {
    id: UuidBytes,
    conv_id: Option<UuidBytes>,
    ch_id: Option<UuidBytes>,
    text: String,
    searchable_text: String,
    key: SortKey,
    is_out: bool,
    sender: Option<String>,
    prefix: Option<Vec<u8>>,
    hidden: bool,
    is_room: bool,
}

impl RawRow {
    fn from_msg(r: &Row<'_>) -> Result<Self, StorageError> {
        let ch_id = opt_blob_uuid(r, 2)?;
        let (text, dir): (String, i64) = (r.get(3)?, r.get(7)?);
        let target = opt_blob_uuid(r, 10)?;
        let searchable_text: String = r.get(11)?;
        Ok(Self {
            id: blob_uuid(r, 0)?,
            conv_id: opt_blob_uuid(r, 1)?,
            ch_id,
            hidden: target.is_some(),
            text,
            searchable_text,
            key: (r.get(4)?, r.get(5)?, r.get(6)?),
            is_out: dir == MESSAGE_DIRECTION_OUTGOING,
            sender: r.get(9)?,
            prefix: None,
            is_room: false,
        })
    }

    fn from_room(r: &Row<'_>) -> Result<Self, StorageError> {
        let ts: u32 = r.get(5)?;
        Ok(Self {
            id: blob_uuid(r, 0)?,
            conv_id: Some(blob_uuid(r, 1)?),
            ch_id: None,
            text: r.get(2)?,
            searchable_text: r.get(8)?,
            key: (f64::from(ts), ts, r.get(6)?),
            is_out: r.get(7)?,
            sender: r.get(3)?,
            prefix: Some(r.get(4)?),
            hidden: false,
            is_room: true,
        })
    }

    fn blocked(&self, blocked: &HashSet<String>) -> bool {
        !self.is_out && self.sender.as_deref().is_some_and(|s| blocked.contains(s))
    }

    fn fallback_hex(&self) -> Option<String> {
        (self.is_room && self.sender.is_none())
            .then(|| self.prefix.as_deref().map(encode_hex_upper))
            .flatten()
    }

    fn display_sender(&self, keep: bool) -> Option<String> {
        if !keep {
            return None;
        }
        if self.is_room {
            (!self.is_out).then(|| {
                self.sender
                    .clone()
                    .unwrap_or_else(|| encode_hex_upper(self.prefix.as_deref().unwrap_or(&[])))
            })
        } else {
            self.sender.clone()
        }
    }

    fn into_conv_hit(self, keep: bool) -> (SortKey, ConversationSearchHit) {
        let (key, sender_name) = (self.key, self.display_sender(keep));
        (
            key,
            ConversationSearchHit {
                id: self.id,
                sort_date: key.0,
                timestamp: key.1,
                text: self.text,
                sender_name,
                author_key_prefix: self.prefix,
                is_outgoing: self.is_out,
            },
        )
    }

    fn into_global_hit(
        self,
        conversation_id: UuidBytes,
        conversation_kind: SearchConversationKind,
        conversation_title: String,
        keep: bool,
    ) -> (SortKey, GlobalMessageSearchHit) {
        let (key, sender_name) = (self.key, self.display_sender(keep));
        (
            key,
            GlobalMessageSearchHit {
                id: self.id,
                conversation_id,
                conversation_kind,
                conversation_title,
                sender_name,
                author_key_prefix: self.prefix,
                is_outgoing: self.is_out,
                text: self.text,
                sort_date: key.0,
                timestamp: key.1,
            },
        )
    }
}

struct Ctx<'a> {
    tokens: Vec<String>,
    fts_terms: Vec<String>,
    short_needles: Vec<String>,
    mecp: bool,
    bounded: usize,
    cancel: &'a AtomicBool,
}

impl<'a> Ctx<'a> {
    fn new(
        raw: &str,
        mecp: bool,
        limit: usize,
        cancel: &'a AtomicBool,
    ) -> Result<Option<Self>, StorageError> {
        let trimmed: String = raw.trim().chars().take(200).collect();
        let (mut seen, mut tokens) = (HashSet::new(), Vec::new());
        for w in trimmed.split_whitespace().map(str::to_lowercase) {
            if seen.insert(w.clone()) {
                tokens.push(w);
                if tokens.len() == 8 {
                    break;
                }
            }
        }
        if tokens.is_empty() || limit == 0 {
            return Ok(None);
        }
        check_cancel(cancel)?;
        let (mut fts_terms, mut short_needles) = (Vec::new(), Vec::new());
        for t in &tokens {
            let s = t.strip_prefix('@').filter(|s| !s.is_empty()).unwrap_or(t);
            if s.chars().count() >= 3 {
                fts_terms.push(format!("\"{}\"", s.replace('"', "\"\"")));
            } else {
                short_needles.push(s.to_owned());
            }
        }
        Ok(Some(Self {
            tokens,
            fts_terms,
            short_needles,
            mecp,
            bounded: limit.min(DEFAULT_SEARCH_LIMIT),
            cancel,
        }))
    }

    fn fts_match(&self, column: Option<&str>) -> Option<String> {
        if self.fts_terms.is_empty() {
            return None;
        }
        let expr = self.fts_terms.join(" AND ");
        Some(match column {
            Some(col) => format!("{col} : ({expr})"),
            None => expr,
        })
    }

    fn sql_scan_limit(&self) -> i64 {
        clamp_sql_limit(
            self.bounded
                .saturating_mul(SEARCH_SQL_SCAN_MULTIPLIER)
                .clamp(self.bounded, MAX_SEARCH_SQL_SCAN_LIMIT),
        )
    }

    fn short_token_predicates(
        &self,
        spec: &TableSpec,
        fts_col: Option<&str>,
        params: &mut Vec<Value>,
    ) -> String {
        let mut pred = String::new();
        for needle in &self.short_needles {
            if spec.table == "room_messages" {
                pred.push_str(
                    " AND (instr(unicode_lower(rm.searchable_text), ?) > 0 OR instr(unicode_lower(rm.author_name), ?) > 0 OR instr(unicode_lower(rm.author_hex), ?) > 0)",
                );
                params.push(Value::Text(needle.clone()));
                params.push(Value::Text(needle.clone()));
                params.push(Value::Text(needle.clone()));
            } else if fts_col == Some("searchable_text") {
                pred.push_str(" AND instr(unicode_lower(m.searchable_text), ?) > 0");
                params.push(Value::Text(needle.clone()));
            } else {
                pred.push_str(
                    " AND (instr(unicode_lower(m.searchable_text), ?) > 0 OR instr(unicode_lower(m.sender_node_name), ?) > 0)",
                );
                params.push(Value::Text(needle.clone()));
                params.push(Value::Text(needle.clone()));
            }
        }
        pred
    }

    fn matches(
        &self,
        raw_text: &str,
        searchable_text: &str,
        sender: Option<&str>,
        hex: Option<&str>,
    ) -> bool {
        if searchable_text.is_empty() {
            return false;
        }
        let prose: Cow<'_, str> = if searchable_text != raw_text {
            Cow::Borrowed(searchable_text)
        } else {
            if is_mco_image_text(raw_text) {
                return false;
            }
            let Some(p) = prose_excluding_sequences(raw_text) else {
                return false;
            };
            p
        };
        let s = prose.as_ref();
        let (tl, norm) = (s.to_lowercase(), normalize_inline_tokens(s));
        let nl = (norm.as_ref() != s).then(|| norm.to_lowercase());
        let (sl, hl) = (sender.map(str::to_lowercase), hex.map(str::to_lowercase));
        self.tokens.iter().all(|t| {
            tl.contains(t)
                || nl.as_deref().is_some_and(|n| n.contains(t))
                || sl.as_deref().is_some_and(|x| x.contains(t))
                || hl.as_deref().is_some_and(|h| h.contains(t))
        })
    }
}

struct TableSpec {
    table: &'static str,
    alias: &'static str,
    fts: &'static str,
    cols: &'static str,
    order: &'static str,
    map: fn(&Row<'_>) -> Result<RawRow, StorageError>,
}

const MESSAGES_SPEC: TableSpec = TableSpec {
    table: "messages",
    alias: "m",
    fts: "messages_fts",
    cols: MCOLS,
    order: M_ORD,
    map: RawRow::from_msg,
};

const ROOMS_SPEC: TableSpec = TableSpec {
    table: "room_messages",
    alias: "rm",
    fts: "room_messages_fts",
    cols: RCOLS,
    order: R_ORD,
    map: RawRow::from_room,
};

struct HitCollector<T> {
    seen: HashSet<UuidBytes>,
    ok: Vec<(T, SortKey)>,
    mecp: Vec<(T, SortKey)>,
}

impl<T> Default for HitCollector<T> {
    fn default() -> Self {
        Self {
            seen: HashSet::new(),
            ok: Vec::new(),
            mecp: Vec::new(),
        }
    }
}

impl<T> HitCollector<T> {
    fn sort_desc(items: &mut [(T, SortKey)]) {
        items.sort_by(|a, b| {
            b.1.0
                .total_cmp(&a.1.0)
                .then_with(|| b.1.1.cmp(&a.1.1))
                .then_with(|| b.1.2.total_cmp(&a.1.2))
        });
    }

    fn finish(mut self, bounded: usize) -> Vec<T> {
        Self::sort_desc(&mut self.ok);
        self.ok.truncate(bounded);
        if !self.mecp.is_empty() {
            Self::sort_desc(&mut self.mecp);
            self.mecp.truncate(bounded.min(MECP_LIM));
            self.ok.extend(self.mecp);
            Self::sort_desc(&mut self.ok);
        }
        self.ok.into_iter().map(|(x, _)| x).collect()
    }
}

struct TableQuery<'a> {
    spec: &'static TableSpec,
    filter: &'a str,
    vals: Vec<Value>,
    fts_col: Option<&'static str>,
}

impl<'a> Ctx<'a> {
    fn query_table<T>(
        &self,
        conn: &Connection,
        q: TableQuery<'_>,
        out: &mut HitCollector<T>,
        mut eval: impl FnMut(RawRow) -> Option<(bool, SortKey, T)>,
    ) -> Result<(), StorageError> {
        let spec = q.spec;
        let mut scan = |sql: &str,
                        params: Vec<Value>,
                        limit: Option<usize>,
                        is_mecp: bool|
         -> Result<(), StorageError> {
            check_cancel(self.cancel)?;
            let mut stmt = conn.prepare(sql)?;
            let mut rows = stmt.query(rusqlite::params_from_iter(params))?;
            let (mut collected, mut idx) = (0usize, 0usize);
            while let Some(r) = rows.next()? {
                if idx.is_multiple_of(500) {
                    check_cancel(self.cancel)?;
                }
                idx += 1;
                let row = (spec.map)(r)?;
                if out.seen.contains(&row.id) {
                    continue;
                }
                let id = row.id;
                let Some((matched, key, item)) = eval(row) else {
                    continue;
                };
                if matched {
                    if !is_mecp {
                        out.seen.insert(id);
                        out.ok.push((item, key));
                        collected += 1;
                        if limit.is_some_and(|l| collected >= l) {
                            break;
                        }
                    }
                } else if is_mecp {
                    out.seen.insert(id);
                    out.mecp.push((item, key));
                }
            }
            Ok(())
        };

        let mut reg_params = q.vals.clone();
        let (join, mut match_pred) = match self.fts_match(q.fts_col) {
            Some(fts_q) => {
                reg_params.push(Value::Text(fts_q));
                (
                    format!(
                        " JOIN {} ON {}.rowid = {}.rowid",
                        spec.fts, spec.fts, spec.alias
                    ),
                    format!(" AND {} MATCH ?", spec.fts),
                )
            }
            None => (String::new(), String::new()),
        };
        if !self.short_needles.is_empty() {
            match_pred.push_str(&self.short_token_predicates(spec, q.fts_col, &mut reg_params));
        }
        reg_params.push(Value::Integer(self.sql_scan_limit()));
        let sql = format!(
            "SELECT {} FROM {} {}{join} WHERE {}{match_pred} {} LIMIT ?;",
            spec.cols, spec.table, spec.alias, q.filter, spec.order
        );
        scan(&sql, reg_params, Some(self.bounded), false)?;

        if self.mecp {
            let mut p = q.vals;
            p.push(Value::Integer(clamp_sql_limit(self.bounded.min(MECP_LIM))));
            let sql = format!(
                "SELECT {} FROM {} {} WHERE {} AND {}.text LIKE 'MECP/%' {} LIMIT ?;",
                spec.cols, spec.table, spec.alias, q.filter, spec.alias, spec.order
            );
            scan(&sql, p, None, true)?;
        }
        Ok(())
    }

    fn query_rooms<T>(
        &self,
        conn: &Connection,
        room_ids: &[UuidBytes],
        out: &mut HitCollector<T>,
        mut eval: impl FnMut(RawRow) -> Option<(bool, SortKey, T)>,
    ) -> Result<(), StorageError> {
        out.seen.clear();
        for chunk in room_ids.chunks(CHUNK_BIND_LIMIT) {
            let ph = vec!["?"; chunk.len()].join(",");
            let filter = format!("rm.session_id IN ({ph})");
            let vals: Vec<Value> = chunk.iter().map(|id| Value::Blob(id.to_vec())).collect();
            self.query_table(
                conn,
                TableQuery {
                    spec: &ROOMS_SPEC,
                    filter: &filter,
                    vals,
                    fts_col: None,
                },
                out,
                &mut eval,
            )?;
        }
        Ok(())
    }
}

fn eval_conv(
    ctx: &Ctx<'_>,
    c: RawRow,
    is_dm: bool,
    blocked: &HashSet<String>,
) -> Option<(bool, SortKey, ConversationSearchHit)> {
    if c.hidden || (!c.is_room && !is_dm && c.blocked(blocked)) {
        return None;
    }
    let keep = c.is_room || !is_dm;
    let sm = if c.is_room {
        c.sender.as_deref()
    } else {
        (!is_dm).then_some(c.sender.as_deref()).flatten()
    };
    let matched = ctx.matches(&c.text, &c.searchable_text, sm, c.fallback_hex().as_deref());
    let (key, hit) = c.into_conv_hit(keep);
    Some((matched, key, hit))
}

impl SqliteStore {
    pub fn search_direct_messages(
        &self,
        radio_id: UuidBytes,
        contact_id: UuidBytes,
        raw_query: &str,
        include_mecp_candidates: bool,
        limit: usize,
        cancel: &AtomicBool,
    ) -> Result<Vec<ConversationSearchHit>, StorageError> {
        let Some(ctx) = Ctx::new(raw_query, include_mecp_candidates, limit, cancel)? else {
            return Ok(Vec::new());
        };
        let empty = HashSet::new();
        let hits = self.with_read_tx(|tx| {
            let mut hits = HitCollector::default();
            ctx.query_table(
                tx,
                TableQuery {
                    spec: &MESSAGES_SPEC,
                    filter: "m.contact_id = ?1 AND +m.radio_id = ?2 AND +m.channel_id IS NULL AND m.reaction_target_message_id IS NULL",
                    vals: vec![Value::Blob(contact_id.to_vec()), Value::Blob(radio_id.to_vec())],
                    fts_col: Some("searchable_text"),
                },
                &mut hits,
                |r| eval_conv(&ctx, r, true, &empty),
            )?;
            Ok(hits)
        })?;
        Ok(hits.finish(ctx.bounded))
    }

    pub fn search_channel_messages(
        &self,
        radio_id: UuidBytes,
        channel_id: UuidBytes,
        raw_query: &str,
        include_mecp_candidates: bool,
        limit: usize,
        cancel: &AtomicBool,
    ) -> Result<Vec<ConversationSearchHit>, StorageError> {
        let Some(ctx) = Ctx::new(raw_query, include_mecp_candidates, limit, cancel)? else {
            return Ok(Vec::new());
        };
        let hits = self.with_read_tx(|tx| {
            let row: Option<(String, Vec<u8>)> = tx
                .query_row(
                    "SELECT name, secret
                     FROM channels
                     WHERE id = ?1 AND radio_id = ?2
                     LIMIT 1;",
                    params![&channel_id[..], &radio_id[..]],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            if !row.is_some_and(|(n, s)| !n.is_empty() || s.iter().any(|&b| b != 0)) {
                return Ok(HitCollector::default());
            }
            let blocked = fetch_blocked(tx, radio_id)?;
            let mut hits = HitCollector::default();
            ctx.query_table(
                tx,
                TableQuery {
                    spec: &MESSAGES_SPEC,
                    filter: "m.channel_id = ?1 AND +m.radio_id = ?2 AND m.reaction_target_message_id IS NULL",
                    vals: vec![Value::Blob(channel_id.to_vec()), Value::Blob(radio_id.to_vec())],
                    fts_col: None,
                },
                &mut hits,
                |r| eval_conv(&ctx, r, false, &blocked),
            )?;
            Ok(hits)
        })?;
        Ok(hits.finish(ctx.bounded))
    }

    pub fn search_room_messages(
        &self,
        radio_id: UuidBytes,
        session_id: UuidBytes,
        raw_query: &str,
        include_mecp_candidates: bool,
        limit: usize,
        cancel: &AtomicBool,
    ) -> Result<Vec<ConversationSearchHit>, StorageError> {
        let Some(ctx) = Ctx::new(raw_query, include_mecp_candidates, limit, cancel)? else {
            return Ok(Vec::new());
        };
        let empty = HashSet::new();
        let hits = self.with_read_tx(|tx| {
            let mut hits = HitCollector::default();
            let sql = "SELECT EXISTS(SELECT 1 FROM remote_node_sessions WHERE id = ?1 AND radio_id = ?2 AND role_raw_value = ?3);";
            if query_exists(
                tx,
                sql,
                params![&session_id[..], &radio_id[..], REMOTE_NODE_ROLE_ROOM_SERVER],
            )? {
                ctx.query_rooms(tx, &[session_id], &mut hits, |r| {
                    eval_conv(&ctx, r, false, &empty)
                })?;
            }
            Ok(hits)
        })?;
        Ok(hits.finish(ctx.bounded))
    }

    #[allow(clippy::too_many_arguments)]
    pub fn search_global_messages(
        &self,
        radio_id: UuidBytes,
        raw_query: &str,
        include_direct: bool,
        include_channels: bool,
        include_rooms: bool,
        include_mecp_candidates: bool,
        limit: usize,
        cancel: &AtomicBool,
    ) -> Result<Vec<GlobalMessageSearchHit>, StorageError> {
        if !(include_direct || include_channels || include_rooms) {
            return Ok(Vec::new());
        }
        let Some(ctx) = Ctx::new(raw_query, include_mecp_candidates, limit, cancel)? else {
            return Ok(Vec::new());
        };
        let hits = self.with_read_tx(|tx| {
            let contacts = if include_direct {
                fetch_contacts(tx, radio_id)?
            } else {
                HashMap::new()
            };
            let channels = if include_channels {
                fetch_channels(tx, radio_id)?
            } else {
                HashMap::new()
            };
            let blocked = if channels.is_empty() {
                HashSet::new()
            } else {
                fetch_blocked(tx, radio_id)?
            };
            let rooms = if include_rooms {
                fetch_rooms(tx, radio_id)?
            } else {
                HashMap::new()
            };
            let mut hits = HitCollector::default();
            if !contacts.is_empty() {
                ctx.query_table(
                    tx,
                    TableQuery {
                        spec: &MESSAGES_SPEC,
                        filter: "m.radio_id = ?1 AND m.channel_id IS NULL AND m.reaction_target_message_id IS NULL",
                        vals: vec![Value::Blob(radio_id.to_vec())],
                        fts_col: Some("searchable_text"),
                    },
                    &mut hits,
                    |c| {
                        if c.hidden {
                            return None;
                        }
                        let cid = c.conv_id?;
                        let title = contacts.get(&cid)?.clone();
                        let matched = ctx.matches(&c.text, &c.searchable_text, None, None);
                        let (key, hit) =
                            c.into_global_hit(cid, SearchConversationKind::Direct, title, false);
                        Some((matched, key, hit))
                    },
                )?;
            }
            if !channels.is_empty() {
                ctx.query_table(
                    tx,
                    TableQuery {
                        spec: &MESSAGES_SPEC,
                        filter: "m.radio_id = ?1 AND m.channel_id IS NOT NULL AND m.reaction_target_message_id IS NULL",
                        vals: vec![Value::Blob(radio_id.to_vec())],
                        fts_col: None,
                    },
                    &mut hits,
                    |c| {
                        if c.hidden || c.blocked(&blocked) {
                            return None;
                        }
                        let ch_id = c.ch_id?;
                        let title = channels.get(&ch_id)?;
                        let keep = !c.is_out;
                        let sm = keep.then_some(c.sender.as_deref()).flatten();
                        let matched = ctx.matches(&c.text, &c.searchable_text, sm, None);
                        let (key, hit) = c.into_global_hit(
                            ch_id,
                            SearchConversationKind::Channel,
                            title.clone(),
                            keep,
                        );
                        Some((matched, key, hit))
                    },
                )?;
            }
            if !rooms.is_empty() {
                let room_ids: Vec<UuidBytes> = rooms.keys().copied().collect();
                ctx.query_rooms(tx, &room_ids, &mut hits, |c| {
                    let sid = c.conv_id?;
                    let title = rooms.get(&sid)?.clone();
                    let matched = ctx.matches(
                        &c.text,
                        &c.searchable_text,
                        c.sender.as_deref(),
                        c.fallback_hex().as_deref(),
                    );
                    let (key, hit) =
                        c.into_global_hit(sid, SearchConversationKind::Room, title, true);
                    Some((matched, key, hit))
                })?;
            }
            Ok(hits)
        })?;
        Ok(hits.finish(ctx.bounded))
    }
}

fn fetch_blocked(conn: &Connection, rid: UuidBytes) -> Result<HashSet<String>, StorageError> {
    let mut names = HashSet::new();
    for sql in [
        "SELECT name FROM blocked_channel_senders WHERE radio_id = ?1;",
        "SELECT name FROM contacts WHERE radio_id = ?1 AND is_blocked != 0;",
    ] {
        names.extend(query_all(conn, sql, [&rid[..]], |r| {
            Ok(r.get::<_, String>(0)?)
        })?);
    }
    Ok(names)
}

fn fetch_contacts(
    conn: &Connection,
    rid: UuidBytes,
) -> Result<HashMap<UuidBytes, String>, StorageError> {
    Ok(query_all(
        conn,
        "SELECT id, COALESCE(nickname, name) FROM contacts WHERE radio_id = ?1 AND is_blocked = 0 AND type_raw_value NOT IN (?2, ?3);",
        params![&rid[..], ContactType::Repeater.as_byte(), ContactType::Sensor.as_byte()],
        |r| Ok((blob_uuid(r, 0)?, r.get::<_, String>(1)?)),
    )?
    .into_iter()
    .collect())
}

fn fetch_channels(
    conn: &Connection,
    rid: UuidBytes,
) -> Result<HashMap<UuidBytes, String>, StorageError> {
    let mut map = HashMap::new();
    for (id, n, s) in query_all(
        conn,
        "SELECT id, name, secret FROM channels WHERE radio_id = ?1;",
        [&rid[..]],
        |r| {
            Ok((
                blob_uuid(r, 0)?,
                r.get::<_, String>(1)?,
                r.get::<_, Vec<u8>>(2)?,
            ))
        },
    )? {
        if !n.is_empty() || s.iter().any(|&b| b != 0) {
            map.insert(id, n);
        }
    }
    Ok(map)
}

fn fetch_rooms(
    conn: &Connection,
    rid: UuidBytes,
) -> Result<HashMap<UuidBytes, String>, StorageError> {
    Ok(query_all(
        conn,
        "SELECT id, name FROM remote_node_sessions WHERE radio_id = ?1 AND role_raw_value = ?2;",
        params![&rid[..], REMOTE_NODE_ROLE_ROOM_SERVER],
        |r| Ok((blob_uuid(r, 0)?, r.get::<_, String>(1)?)),
    )?
    .into_iter()
    .collect())
}

fn normalize_inline_tokens(text: &str) -> Cow<'_, str> {
    let s = if text.contains('<') {
        let (bytes, mut out, mut copied, mut i) = (text.as_bytes(), String::new(), 0usize, 0usize);
        while i < bytes.len() {
            if bytes[i] == b'<'
                && let Some((end, name)) = parse_share_at(text, i)
            {
                out.push_str(&text[copied..i]);
                out.push_str(name);
                copied = end;
                i = end;
                continue;
            }
            i += 1;
        }
        if copied == 0 {
            Cow::Borrowed(text)
        } else {
            out.push_str(&text[copied..]);
            Cow::Owned(out)
        }
    } else {
        Cow::Borrowed(text)
    };
    if !s.contains("@[") {
        return s;
    }
    let (mut out, mut rest) = (String::with_capacity(s.len()), s.as_ref());
    while let Some(idx) = rest.find("@[") {
        out.push_str(&rest[..idx]);
        let after = &rest[idx + 2..];
        if let Some(end) = after.find(']').filter(|&e| e > 0) {
            out.push('@');
            out.push_str(&after[..end]);
            rest = &after[end + 1..];
        } else {
            out.push_str("@[");
            rest = after;
        }
    }
    out.push_str(rest);
    Cow::Owned(out)
}

fn parse_share_at(text: &str, start: usize) -> Option<(usize, &str)> {
    let b = text.as_bytes();
    let (ks, ke) = (start + 1, (start + 1).checked_add(64)?);
    if !b.get(ks..ke)?.iter().all(u8::is_ascii_hexdigit) || b.get(ke) != Some(&b':') {
        return None;
    }
    let mut cur = ke + 1;
    while b.get(cur).is_some_and(u8::is_ascii_digit) {
        cur += 1;
    }
    if cur == ke + 1 || b.get(cur) != Some(&b':') {
        return None;
    }
    ContactType::from_known_byte(text[ke + 1..cur].parse::<u8>().ok()?)?;
    let rel = b
        .get(cur + 1..)?
        .iter()
        .position(|&c| c == b'>')
        .filter(|&r| r > 0)?;
    text.get(cur + 1..cur + 1 + rel).map(|s| (cur + 2 + rel, s))
}

fn check_cancel(cancel: &AtomicBool) -> Result<(), StorageError> {
    if cancel.load(Ordering::Acquire) {
        Err(StorageError::Cancelled)
    } else {
        Ok(())
    }
}
