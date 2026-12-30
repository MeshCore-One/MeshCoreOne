use crate::codec::uuid_v4::UuidBytes;
use crate::db::{SqliteStore, blob_uuid, opt_blob_uuid, query_all, query_exists};
use crate::error::StorageError;
use crate::store::messages::MESSAGE_DIRECTION_OUTGOING;
use crate::store::{CHUNK_BIND_LIMIT, clamp_sql_limit};
use mc1_codecs::media::{is_mco_image_text, prose_excluding_sequences};
use meshcore::{ContactType, encode_hex_upper};
use rusqlite::{Connection, OptionalExtension, Row, params, types::Value};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};

pub const DEFAULT_SEARCH_LIMIT: usize = 200;
const MECP_LIM: usize = 200;
const SEARCH_SQL_BATCH_LIMIT: usize = 500;
const MCOLS: &str = "m.id, m.contact_id, m.channel_id, m.text, m.sort_date_ms, m.timestamp, m.created_at_ms, m.direction_raw_value, m.status, m.sender_node_name, m.searchable_text";
const RCOLS: &str = "rm.id, rm.room_membership_id, rm.text, rm.author_name, rm.author_kind, rm.author_key_prefix, rm.timestamp, rm.created_at_ms, rm.searchable_text";
const M_ORD: &str =
    "ORDER BY m.sort_date_ms DESC, m.timestamp DESC, m.created_at_ms DESC, m.id DESC";
const R_ORD: &str = "ORDER BY rm.timestamp DESC, rm.created_at_ms DESC, rm.id DESC";

const CHANNEL_UNBLOCKED_PRED: &str = "AND (m.direction_raw_value = 1 OR m.sender_node_name IS NULL OR (m.sender_node_name NOT IN (SELECT name FROM blocked_channel_senders WHERE radio_id = ?) AND m.sender_node_name NOT IN (SELECT name FROM contacts WHERE radio_id = ? AND is_blocked != 0)))";
const ROOM_UNBLOCKED_PRED: &str = "AND (rm.author_kind = 'self_local' OR rm.author_key_prefix IS NULL OR rm.author_key_prefix NOT IN (SELECT substr(c.public_key, 1, 4) FROM contacts c WHERE c.radio_id = ? AND c.is_blocked != 0))";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum SearchConversationKind {
    Direct,
    Channel,
    Room,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConversationSearchHit {
    pub id: UuidBytes,
    pub sort_date_ms: i64,
    pub timestamp: u32,
    pub text: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GlobalMessageSearchHit {
    pub id: UuidBytes,
    pub conversation_id: UuidBytes,
    pub conversation_kind: SearchConversationKind,
    pub conversation_title: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
    pub text: String,
    pub sort_date_ms: i64,
    pub timestamp: u32,
}

type SortKey = (i64, u32, i64);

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
    is_room: bool,
}

impl RawRow {
    fn from_msg(r: &Row<'_>) -> Result<Self, StorageError> {
        let ch_id = opt_blob_uuid(r, 2)?;
        let (text, dir): (String, i64) = (r.get(3)?, r.get(7)?);
        let searchable_text: String = r.get(10)?;
        Ok(Self {
            id: blob_uuid(r, 0)?,
            conv_id: opt_blob_uuid(r, 1)?,
            ch_id,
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
        let author_kind: String = r.get(4)?;
        let ts: u32 = r.get(6)?;
        let created_at_ms: i64 = r.get(7)?;
        let sort_ms = if ts > 0 {
            i64::from(ts) * 1_000
        } else {
            created_at_ms
        };
        Ok(Self {
            id: blob_uuid(r, 0)?,
            conv_id: Some(blob_uuid(r, 1)?),
            ch_id: None,
            text: r.get(2)?,
            searchable_text: r.get(8)?,
            key: (sort_ms, ts, created_at_ms),
            is_out: author_kind == "self_local",
            sender: r.get(3)?,
            prefix: r.get(5)?,
            is_room: true,
        })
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
            if self.is_out {
                None
            } else {
                self.sender
                    .clone()
                    .or_else(|| self.prefix.as_deref().map(encode_hex_upper))
            }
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
                sort_date_ms: key.0,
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
                sort_date_ms: key.0,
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

    fn short_token_predicates(
        &self,
        spec: &TableSpec,
        fts_col: Option<&str>,
        params: &mut Vec<Value>,
    ) -> String {
        let mut pred = String::new();
        for needle in &self.short_needles {
            if spec.table == "room_messages" {
                let p1 = short_needle_col_expr("rm.searchable_text", needle);
                let p2 = short_needle_col_expr("rm.author_name", needle);
                let p3 = short_needle_col_expr("rm.author_hex", needle);
                pred.push_str(&format!(" AND ({p1} OR {p2} OR {p3})"));
                params.push(Value::Text(needle.clone()));
                params.push(Value::Text(needle.clone()));
                params.push(Value::Text(needle.clone()));
            } else if fts_col == Some("searchable_text") {
                let p1 = short_needle_col_expr("m.searchable_text", needle);
                pred.push_str(&format!(" AND {p1}"));
                params.push(Value::Text(needle.clone()));
            } else {
                let p1 = short_needle_col_expr("m.searchable_text", needle);
                let p2 = short_needle_col_expr("m.sender_node_name", needle);
                pred.push_str(&format!(" AND ({p1} OR {p2})"));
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

fn short_needle_col_expr(col: &str, needle: &str) -> String {
    if needle
        .chars()
        .all(|c| c.to_lowercase().eq(c.to_uppercase()))
    {
        format!("instr({col}, ?) > 0")
    } else if needle.is_ascii() && !needle.contains(['k', 's']) {
        format!("instr(lower({col}), ?) > 0")
    } else {
        format!("instr(unicode_lower({col}), ?) > 0")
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
                .cmp(&a.1.0)
                .then_with(|| b.1.1.cmp(&a.1.1))
                .then_with(|| b.1.2.cmp(&a.1.2))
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
        let cursor_clause = if spec.table == "room_messages" {
            " AND (rm.timestamp, rm.created_at_ms, rm.id) < (?, ?, ?)"
        } else {
            " AND (m.sort_date_ms, m.timestamp, m.created_at_ms, m.id) < (?, ?, ?, ?)"
        };

        let mut scan_paged = |join: &str,
                              pred: &str,
                              base_params: Vec<Value>,
                              target_limit: usize,
                              is_mecp: bool|
         -> Result<(), StorageError> {
            let batch_limit = clamp_sql_limit(SEARCH_SQL_BATCH_LIMIT);
            let mut cursor: Option<(SortKey, UuidBytes)> = None;
            let mut collected = 0usize;
            loop {
                check_cancel(self.cancel)?;
                let mut params = base_params.clone();
                let cur_pred = if let Some((ck, cid)) = cursor {
                    if spec.table == "room_messages" {
                        params.push(Value::Integer(i64::from(ck.1)));
                        params.push(Value::Integer(ck.2));
                        params.push(Value::Blob(cid.to_vec()));
                    } else {
                        params.push(Value::Integer(ck.0));
                        params.push(Value::Integer(i64::from(ck.1)));
                        params.push(Value::Integer(ck.2));
                        params.push(Value::Blob(cid.to_vec()));
                    }
                    cursor_clause
                } else {
                    ""
                };
                params.push(Value::Integer(batch_limit));
                let sql = format!(
                    "SELECT {} FROM {} {}{join} WHERE {}{pred}{cur_pred} {} LIMIT ?;",
                    spec.cols, spec.table, spec.alias, q.filter, spec.order
                );
                let mut stmt = conn.prepare(&sql)?;
                let mut rows = stmt.query(rusqlite::params_from_iter(params))?;
                let mut fetched_in_batch = 0usize;
                let mut last_cursor: Option<(SortKey, UuidBytes)> = None;
                while let Some(r) = rows.next()? {
                    fetched_in_batch += 1;
                    let row = (spec.map)(r)?;
                    last_cursor = Some((row.key, row.id));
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
                            if collected >= target_limit {
                                return Ok(());
                            }
                        }
                    } else if is_mecp {
                        out.seen.insert(id);
                        out.mecp.push((item, key));
                        collected += 1;
                        if collected >= target_limit {
                            return Ok(());
                        }
                    }
                }
                if fetched_in_batch < SEARCH_SQL_BATCH_LIMIT || last_cursor.is_none() {
                    break;
                }
                cursor = last_cursor;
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
        scan_paged(&join, &match_pred, reg_params, self.bounded, false)?;

        if self.mecp {
            let mecp_pred = format!(" AND {}.text LIKE 'MECP/%'", spec.alias);
            scan_paged("", &mecp_pred, q.vals, self.bounded.min(MECP_LIM), true)?;
        }
        Ok(())
    }

    fn query_rooms<T>(
        &self,
        conn: &Connection,
        radio_id: UuidBytes,
        room_ids: &[UuidBytes],
        out: &mut HitCollector<T>,
        mut eval: impl FnMut(RawRow) -> Option<(bool, SortKey, T)>,
    ) -> Result<(), StorageError> {
        out.seen.clear();
        for chunk in room_ids.chunks(CHUNK_BIND_LIMIT.saturating_sub(8)) {
            let ph = vec!["?"; chunk.len()].join(",");
            let filter = format!("rm.room_membership_id IN ({ph}) {ROOM_UNBLOCKED_PRED}");
            let mut vals: Vec<Value> = Vec::with_capacity(chunk.len() + 1);
            vals.extend(chunk.iter().map(|id| Value::Blob(id.to_vec())));
            vals.push(Value::Blob(radio_id.to_vec()));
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
) -> Option<(bool, SortKey, ConversationSearchHit)> {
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
        let hits = self.with_read_tx(|tx| {
            let mut hits = HitCollector::default();
            ctx.query_table(
                tx,
                TableQuery {
                    spec: &MESSAGES_SPEC,
                    filter: "m.contact_id = ? AND +m.radio_id = ? AND +m.channel_id IS NULL",
                    vals: vec![
                        Value::Blob(contact_id.to_vec()),
                        Value::Blob(radio_id.to_vec()),
                    ],
                    fts_col: Some("searchable_text"),
                },
                &mut hits,
                |r| eval_conv(&ctx, r, true),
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
            let filter = format!("m.channel_id = ? AND +m.radio_id = ? {CHANNEL_UNBLOCKED_PRED}");
            let mut hits = HitCollector::default();
            ctx.query_table(
                tx,
                TableQuery {
                    spec: &MESSAGES_SPEC,
                    filter: &filter,
                    vals: vec![
                        Value::Blob(channel_id.to_vec()),
                        Value::Blob(radio_id.to_vec()),
                        Value::Blob(radio_id.to_vec()),
                        Value::Blob(radio_id.to_vec()),
                    ],
                    fts_col: None,
                },
                &mut hits,
                |r| eval_conv(&ctx, r, false),
            )?;
            Ok(hits)
        })?;
        Ok(hits.finish(ctx.bounded))
    }

    pub fn search_room_messages(
        &self,
        radio_id: UuidBytes,
        room_membership_id: UuidBytes,
        raw_query: &str,
        include_mecp_candidates: bool,
        limit: usize,
        cancel: &AtomicBool,
    ) -> Result<Vec<ConversationSearchHit>, StorageError> {
        let Some(ctx) = Ctx::new(raw_query, include_mecp_candidates, limit, cancel)? else {
            return Ok(Vec::new());
        };
        let hits = self.with_read_tx(|tx| {
            let mut hits = HitCollector::default();
            let sql =
                "SELECT EXISTS(SELECT 1 FROM room_memberships WHERE id = ?1 AND radio_id = ?2);";
            if query_exists(tx, sql, params![&room_membership_id[..], &radio_id[..]])? {
                ctx.query_rooms(tx, radio_id, &[room_membership_id], &mut hits, |r| {
                    eval_conv(&ctx, r, false)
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
                        filter: "m.radio_id = ? AND m.channel_id IS NULL",
                        vals: vec![Value::Blob(radio_id.to_vec())],
                        fts_col: Some("searchable_text"),
                    },
                    &mut hits,
                    |c| {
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
                let filter =
                    format!("m.radio_id = ? AND m.channel_id IS NOT NULL {CHANNEL_UNBLOCKED_PRED}");
                ctx.query_table(
                    tx,
                    TableQuery {
                        spec: &MESSAGES_SPEC,
                        filter: &filter,
                        vals: vec![
                            Value::Blob(radio_id.to_vec()),
                            Value::Blob(radio_id.to_vec()),
                            Value::Blob(radio_id.to_vec()),
                        ],
                        fts_col: None,
                    },
                    &mut hits,
                    |c| {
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
                ctx.query_rooms(tx, radio_id, &room_ids, &mut hits, |c| {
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
        "SELECT id, name FROM room_memberships WHERE radio_id = ?1;",
        [&rid[..]],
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
