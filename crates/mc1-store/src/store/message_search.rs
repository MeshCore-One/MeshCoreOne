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

// ---------------------------------------------------------------------------
// Wave 5: Full Rust-side structured search filtering & keyset cursor paging
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MessageSearchCursor {
    pub sort_date_ms: i64,
    pub admitted_seq: i64,
    pub message_id: UuidBytes,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SearchConversationTarget {
    Direct { contact_id: UuidBytes },
    Channel { channel_id: UuidBytes },
    Room { room_membership_id: UuidBytes },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MessageSearchFilter {
    pub raw_query: String,
    pub locale: Option<String>,
    pub sender_filter: Option<String>,
    pub outgoing_only: Option<bool>,
    pub has_image: bool,
    pub has_music: bool,
    pub has_media: bool,
    pub has_link: bool,
    pub has_reaction: bool,
    pub has_mecp: bool,
    pub min_sort_date_ms: Option<i64>,
    pub max_sort_date_ms: Option<i64>,
    pub include_direct: bool,
    pub include_channels: bool,
    pub include_rooms: bool,
    pub contact_id: Option<UuidBytes>,
    pub channel_id: Option<UuidBytes>,
    pub room_membership_id: Option<UuidBytes>,
}

impl Default for MessageSearchFilter {
    fn default() -> Self {
        Self {
            raw_query: String::new(),
            locale: None,
            sender_filter: None,
            outgoing_only: None,
            has_image: false,
            has_music: false,
            has_media: false,
            has_link: false,
            has_reaction: false,
            has_mecp: false,
            min_sort_date_ms: None,
            max_sort_date_ms: None,
            include_direct: true,
            include_channels: true,
            include_rooms: true,
            contact_id: None,
            channel_id: None,
            room_membership_id: None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConversationSearchHitV2 {
    pub id: UuidBytes,
    pub admitted_seq: i64,
    pub sort_date_ms: i64,
    pub timestamp: u32,
    pub text: String,
    pub sender_name: Option<String>,
    pub author_key_prefix: Option<Vec<u8>>,
    pub is_outgoing: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ConversationSearchPage {
    pub hits: Vec<ConversationSearchHitV2>,
    pub next_cursor: Option<MessageSearchCursor>,
    pub has_more: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GlobalMessageSearchHitV2 {
    pub radio_id: UuidBytes,
    pub id: UuidBytes,
    pub admitted_seq: i64,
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

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct GlobalMessageSearchPage {
    pub hits: Vec<GlobalMessageSearchHitV2>,
    pub next_cursor: Option<MessageSearchCursor>,
    pub has_more: bool,
}

const MCOLS_V2: &str = "m.id, m.radio_id, m.contact_id, m.channel_id, m.text, m.sort_date_ms, m.admitted_seq, m.timestamp, m.direction_raw_value, m.sender_node_name, m.searchable_text, m.payload_kind, m.has_inline_media, m.link_preview_url, m.reaction_summary";
const RCOLS_V2: &str = "rm.id, rm.room_membership_id, rm.text, rm.author_name, rm.author_kind, rm.author_key_prefix, rm.timestamp, rm.created_at_ms, rm.admitted_seq, rm.searchable_text, rm.has_inline_media";
const M_ORD_V2: &str = "ORDER BY m.sort_date_ms DESC, m.admitted_seq DESC, m.id DESC";
const R_SORT_EXPR: &str =
    "(CASE WHEN rm.timestamp > 0 THEN rm.timestamp * 1000 ELSE rm.created_at_ms END)";
const R_ORD_V2: &str = "ORDER BY (CASE WHEN rm.timestamp > 0 THEN rm.timestamp * 1000 ELSE rm.created_at_ms END) DESC, rm.admitted_seq DESC, rm.id DESC";

type KeysetKey = (i64, i64, UuidBytes);

struct RawRowV2 {
    radio_id: UuidBytes,
    id: UuidBytes,
    admitted_seq: i64,
    sort_date_ms: i64,
    timestamp: u32,
    conv_id: Option<UuidBytes>,
    ch_id: Option<UuidBytes>,
    text: String,
    searchable_text: String,
    is_out: bool,
    sender: Option<String>,
    prefix: Option<Vec<u8>>,
    payload_kind: String,
    has_inline_media: bool,
    link_preview_url: Option<String>,
    reaction_summary: Option<String>,
    is_room: bool,
}

impl RawRowV2 {
    fn from_msg(r: &Row<'_>) -> Result<Self, StorageError> {
        let dir: i64 = r.get(8)?;
        Ok(Self {
            id: blob_uuid(r, 0)?,
            radio_id: blob_uuid(r, 1)?,
            conv_id: opt_blob_uuid(r, 2)?,
            ch_id: opt_blob_uuid(r, 3)?,
            text: r.get(4)?,
            sort_date_ms: r.get(5)?,
            admitted_seq: r.get(6)?,
            timestamp: r.get(7)?,
            is_out: dir == MESSAGE_DIRECTION_OUTGOING,
            sender: r.get(9)?,
            searchable_text: r.get(10)?,
            payload_kind: r.get(11)?,
            has_inline_media: r.get::<_, i64>(12)? != 0,
            link_preview_url: r.get(13)?,
            reaction_summary: r.get(14)?,
            prefix: None,
            is_room: false,
        })
    }

    fn from_room(radio_id: UuidBytes, r: &Row<'_>) -> Result<Self, StorageError> {
        let author_kind: String = r.get(4)?;
        let ts: u32 = r.get(6)?;
        let created_at_ms: i64 = r.get(7)?;
        let sort_date_ms = if ts > 0 {
            i64::from(ts) * 1_000
        } else {
            created_at_ms
        };
        Ok(Self {
            radio_id,
            id: blob_uuid(r, 0)?,
            conv_id: Some(blob_uuid(r, 1)?),
            ch_id: None,
            text: r.get(2)?,
            sender: r.get(3)?,
            is_out: author_kind == "self_local",
            prefix: r.get(5)?,
            timestamp: ts,
            sort_date_ms,
            admitted_seq: r.get(8)?,
            searchable_text: r.get(9)?,
            has_inline_media: r.get::<_, i64>(10)? != 0,
            payload_kind: "text".to_owned(),
            link_preview_url: None,
            reaction_summary: None,
            is_room: true,
        })
    }

    fn key(&self) -> KeysetKey {
        (self.sort_date_ms, self.admitted_seq, self.id)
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
}

struct ParsedSearchQuery<'a> {
    tokens: Vec<String>,
    fts_terms: Vec<String>,
    short_needles: Vec<String>,
    sender_filters: Vec<String>,
    outgoing_only: Option<bool>,
    has_image: bool,
    has_music: bool,
    has_media: bool,
    has_link: bool,
    has_reaction: bool,
    has_mecp: bool,
    min_sort_date_ms: Option<i64>,
    max_sort_date_ms: Option<i64>,
    locale: String,
    mecp_candidate_scan: bool,
    limit: usize,
    cursor: Option<MessageSearchCursor>,
    cancel: &'a AtomicBool,
}

fn contains_link_url(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    lower.contains("http://") || lower.contains("https://") || lower.contains("meshcore://")
}

impl<'a> ParsedSearchQuery<'a> {
    fn build(
        filter: &MessageSearchFilter,
        cursor: Option<MessageSearchCursor>,
        limit: usize,
        cancel: &'a AtomicBool,
    ) -> Result<Option<Self>, StorageError> {
        if limit == 0 {
            return Ok(None);
        }
        check_cancel(cancel)?;
        let locale = filter.locale.as_deref().unwrap_or("en").to_owned();
        let trimmed: String = filter.raw_query.trim().chars().take(200).collect();

        let mut seen = HashSet::new();
        let mut tokens = Vec::new();
        let mut sender_filters = Vec::new();
        if let Some(sf) = filter
            .sender_filter
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            sender_filters.push(sf.to_lowercase());
        }
        let mut has_image = filter.has_image;
        let mut has_music = filter.has_music;
        let mut has_media = filter.has_media;
        let mut has_link = filter.has_link;
        let mut has_reaction = filter.has_reaction;
        let mut has_mecp = filter.has_mecp;

        for word in trimmed.split_whitespace() {
            let lower = word.to_lowercase();
            if let Some(rest) = lower.strip_prefix("from:") {
                if !rest.is_empty() {
                    sender_filters.push(rest.to_owned());
                    continue;
                }
            } else if let Some(rest) = lower.strip_prefix("has:") {
                match rest {
                    "image" | "img" | "photo" => {
                        has_image = true;
                        continue;
                    }
                    "music" | "seq" | "audio" => {
                        has_music = true;
                        continue;
                    }
                    "media" => {
                        has_media = true;
                        continue;
                    }
                    "link" | "url" => {
                        has_link = true;
                        continue;
                    }
                    "reaction" | "reactions" => {
                        has_reaction = true;
                        continue;
                    }
                    "mecp" => {
                        has_mecp = true;
                        continue;
                    }
                    _ => {}
                }
            }
            if seen.insert(lower.clone()) && tokens.len() < 8 {
                tokens.push(lower);
            }
        }

        let has_structured = !sender_filters.is_empty()
            || filter.outgoing_only.is_some()
            || has_image
            || has_music
            || has_media
            || has_link
            || has_reaction
            || has_mecp
            || filter.min_sort_date_ms.is_some()
            || filter.max_sort_date_ms.is_some();

        if tokens.is_empty() && !has_structured {
            return Ok(None);
        }

        let mut fts_terms = Vec::new();
        let mut short_needles = Vec::new();
        for t in &tokens {
            let s = t.strip_prefix('@').filter(|s| !s.is_empty()).unwrap_or(t);
            if s.chars().count() >= 3 {
                fts_terms.push(format!("\"{}\"", s.replace('"', "\"\"")));
            } else {
                short_needles.push(s.to_owned());
            }
        }

        let mecp_candidate_scan = !tokens.is_empty()
            && mc1_codecs::mecp_catalog::mecp_contains_matching_phrase(&tokens, &locale);

        Ok(Some(Self {
            tokens,
            fts_terms,
            short_needles,
            sender_filters,
            outgoing_only: filter.outgoing_only,
            has_image,
            has_music,
            has_media,
            has_link,
            has_reaction,
            has_mecp,
            min_sort_date_ms: filter.min_sort_date_ms,
            max_sort_date_ms: filter.max_sort_date_ms,
            locale,
            mecp_candidate_scan,
            limit: limit.min(DEFAULT_SEARCH_LIMIT),
            cursor,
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

    fn matches_row(&self, row: &RawRowV2, sender: Option<&str>, hex: Option<&str>) -> bool {
        if let Some(out) = self.outgoing_only
            && row.is_out != out
        {
            return false;
        }
        if let Some(min_ms) = self.min_sort_date_ms
            && row.sort_date_ms < min_ms
        {
            return false;
        }
        if let Some(max_ms) = self.max_sort_date_ms
            && row.sort_date_ms > max_ms
        {
            return false;
        }
        let is_img = row.payload_kind == "mco_image" || is_mco_image_text(&row.text);
        let is_mus = row.payload_kind == "mesh_seq"
            || mc1_codecs::media::parse_channel_mesh_seq(&row.text).is_some()
            || row.text.contains("sq1:");
        if self.has_image && !is_img {
            return false;
        }
        if self.has_music && !is_mus {
            return false;
        }
        if self.has_media && !(is_img || is_mus || row.has_inline_media) {
            return false;
        }
        if self.has_link && row.link_preview_url.is_none() && !contains_link_url(&row.text) {
            return false;
        }
        if self.has_reaction
            && !row
                .reaction_summary
                .as_deref()
                .is_some_and(|s| !s.is_empty())
        {
            return false;
        }
        let is_mecp = mc1_codecs::mecp::decode(&row.text).is_some();
        if self.has_mecp && !is_mecp {
            return false;
        }
        if !self.sender_filters.is_empty() {
            let sl = sender.map(str::to_lowercase);
            let hl = hex.map(str::to_lowercase);
            let ok = self.sender_filters.iter().all(|sf| {
                sl.as_deref().is_some_and(|s| s.contains(sf))
                    || hl.as_deref().is_some_and(|h| h.contains(sf))
            });
            if !ok {
                return false;
            }
        }
        if self.tokens.is_empty() {
            return true;
        }

        if is_mco_image_text(&row.text) {
            return false;
        }
        let mecp_localized = if is_mecp {
            mc1_codecs::mecp_catalog::searchable_text_localized(&row.text, &self.locale)
        } else {
            None
        };
        let mecp_display = if is_mecp {
            Some(mc1_codecs::mecp_catalog::mecp_display_text(
                &row.text,
                &self.locale,
            ))
        } else {
            None
        };

        let prose_owned: Option<String> = if row.searchable_text != row.text {
            Some(row.searchable_text.clone())
        } else {
            prose_excluding_sequences(&row.text).map(|c| c.into_owned())
        };
        let base_text = prose_owned.as_deref().unwrap_or("");
        let base_lower = base_text.to_lowercase();
        let norm = normalize_inline_tokens(base_text);
        let norm_lower = (norm.as_ref() != base_text).then(|| norm.to_lowercase());
        let mecp_loc_lower = mecp_localized.as_deref().map(str::to_lowercase);
        let mecp_disp_lower = mecp_display.as_deref().map(str::to_lowercase);
        let sl = sender.map(str::to_lowercase);
        let hl = hex.map(str::to_lowercase);

        self.tokens.iter().all(|t| {
            base_lower.contains(t)
                || norm_lower.as_deref().is_some_and(|n| n.contains(t))
                || mecp_loc_lower.as_deref().is_some_and(|m| m.contains(t))
                || mecp_disp_lower.as_deref().is_some_and(|m| m.contains(t))
                || sl.as_deref().is_some_and(|x| x.contains(t))
                || hl.as_deref().is_some_and(|h| h.contains(t))
        })
    }

    fn append_time_and_cursor_preds(
        &self,
        is_room: bool,
        cursor: Option<KeysetKey>,
        pred: &mut String,
        params: &mut Vec<Value>,
    ) {
        let sort_expr = if is_room {
            R_SORT_EXPR
        } else {
            "m.sort_date_ms"
        };
        let seq_col = if is_room {
            "rm.admitted_seq"
        } else {
            "m.admitted_seq"
        };
        let id_col = if is_room { "rm.id" } else { "m.id" };

        if let Some(min_ms) = self.min_sort_date_ms {
            pred.push_str(&format!(" AND {sort_expr} >= ?"));
            params.push(Value::Integer(min_ms));
        }
        if let Some(max_ms) = self.max_sort_date_ms {
            pred.push_str(&format!(" AND {sort_expr} <= ?"));
            params.push(Value::Integer(max_ms));
        }
        if let Some((c_sort, c_seq, c_id)) = cursor {
            pred.push_str(&format!(
                " AND ({sort_expr}, {seq_col}, {id_col}) < (?, ?, ?)"
            ));
            params.push(Value::Integer(c_sort));
            params.push(Value::Integer(c_seq));
            params.push(Value::Blob(c_id.to_vec()));
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn scan_messages<T>(
        &self,
        conn: &Connection,
        base_filter: &str,
        base_vals: Vec<Value>,
        fts_col: Option<&str>,
        probe_limit: usize,
        seen: &mut HashSet<UuidBytes>,
        out: &mut Vec<(KeysetKey, T)>,
        mut eval: impl FnMut(RawRowV2) -> Option<(KeysetKey, T)>,
    ) -> Result<(), StorageError> {
        let mut run_pass = |use_fts: bool, mecp_only: bool| -> Result<(), StorageError> {
            let mut batch_cursor: Option<KeysetKey> = self
                .cursor
                .map(|c| (c.sort_date_ms, c.admitted_seq, c.message_id));
            let mut collected = 0usize;
            let batch_limit = clamp_sql_limit(SEARCH_SQL_BATCH_LIMIT);
            loop {
                check_cancel(self.cancel)?;
                let mut params = base_vals.clone();
                let mut join = String::new();
                let mut pred = String::new();
                if use_fts {
                    if let Some(fts_q) = self.fts_match(fts_col) {
                        join.push_str(" JOIN messages_fts ON messages_fts.rowid = m.rowid");
                        pred.push_str(" AND messages_fts MATCH ?");
                        params.push(Value::Text(fts_q));
                    }
                    for needle in &self.short_needles {
                        if fts_col == Some("searchable_text") {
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
                } else if mecp_only {
                    pred.push_str(" AND m.text LIKE 'MECP/%'");
                }
                self.append_time_and_cursor_preds(false, batch_cursor, &mut pred, &mut params);
                params.push(Value::Integer(batch_limit));
                let sql = format!(
                    "SELECT {MCOLS_V2} FROM messages m{join} WHERE {base_filter}{pred} {M_ORD_V2} LIMIT ?;"
                );
                let mut stmt = conn.prepare(&sql)?;
                let mut rows = stmt.query(rusqlite::params_from_iter(params))?;
                let mut fetched = 0usize;
                let mut last_key: Option<KeysetKey> = None;
                while let Some(r) = rows.next()? {
                    fetched += 1;
                    let row = RawRowV2::from_msg(r)?;
                    let k = row.key();
                    last_key = Some(k);
                    if seen.contains(&row.id) {
                        continue;
                    }
                    let id = row.id;
                    if let Some((key, item)) = eval(row) {
                        seen.insert(id);
                        out.push((key, item));
                        collected += 1;
                        if collected >= probe_limit {
                            return Ok(());
                        }
                    }
                }
                if fetched < SEARCH_SQL_BATCH_LIMIT || last_key.is_none() {
                    break;
                }
                batch_cursor = last_key;
            }
            Ok(())
        };

        let use_fts = !self.tokens.is_empty();
        run_pass(use_fts, false)?;
        if self.mecp_candidate_scan {
            run_pass(false, true)?;
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    fn scan_rooms<T>(
        &self,
        conn: &Connection,
        radio_id: UuidBytes,
        room_ids: &[UuidBytes],
        probe_limit: usize,
        seen: &mut HashSet<UuidBytes>,
        out: &mut Vec<(KeysetKey, T)>,
        mut eval: impl FnMut(RawRowV2) -> Option<(KeysetKey, T)>,
    ) -> Result<(), StorageError> {
        if room_ids.is_empty() {
            return Ok(());
        }
        let mut run_pass = |use_fts: bool, mecp_only: bool| -> Result<(), StorageError> {
            for chunk in room_ids.chunks(CHUNK_BIND_LIMIT.saturating_sub(12)) {
                let ph = vec!["?"; chunk.len()].join(",");
                let base_filter = format!("rm.room_membership_id IN ({ph}) {ROOM_UNBLOCKED_PRED}");
                let mut base_vals: Vec<Value> = Vec::with_capacity(chunk.len() + 1);
                base_vals.extend(chunk.iter().map(|id| Value::Blob(id.to_vec())));
                base_vals.push(Value::Blob(radio_id.to_vec()));

                let mut batch_cursor: Option<KeysetKey> = self
                    .cursor
                    .map(|c| (c.sort_date_ms, c.admitted_seq, c.message_id));
                let mut collected = 0usize;
                let batch_limit = clamp_sql_limit(SEARCH_SQL_BATCH_LIMIT);
                loop {
                    check_cancel(self.cancel)?;
                    let mut params = base_vals.clone();
                    let mut join = String::new();
                    let mut pred = String::new();
                    if use_fts {
                        if let Some(fts_q) = self.fts_match(None) {
                            join.push_str(
                                " JOIN room_messages_fts ON room_messages_fts.rowid = rm.rowid",
                            );
                            pred.push_str(" AND room_messages_fts MATCH ?");
                            params.push(Value::Text(fts_q));
                        }
                        for needle in &self.short_needles {
                            let p1 = short_needle_col_expr("rm.searchable_text", needle);
                            let p2 = short_needle_col_expr("rm.author_name", needle);
                            let p3 = short_needle_col_expr("rm.author_hex", needle);
                            pred.push_str(&format!(" AND ({p1} OR {p2} OR {p3})"));
                            params.push(Value::Text(needle.clone()));
                            params.push(Value::Text(needle.clone()));
                            params.push(Value::Text(needle.clone()));
                        }
                    } else if mecp_only {
                        pred.push_str(" AND rm.text LIKE 'MECP/%'");
                    }
                    self.append_time_and_cursor_preds(true, batch_cursor, &mut pred, &mut params);
                    params.push(Value::Integer(batch_limit));
                    let sql = format!(
                        "SELECT {RCOLS_V2} FROM room_messages rm{join} WHERE {base_filter}{pred} {R_ORD_V2} LIMIT ?;"
                    );
                    let mut stmt = conn.prepare(&sql)?;
                    let mut rows = stmt.query(rusqlite::params_from_iter(params))?;
                    let mut fetched = 0usize;
                    let mut last_key: Option<KeysetKey> = None;
                    while let Some(r) = rows.next()? {
                        fetched += 1;
                        let row = RawRowV2::from_room(radio_id, r)?;
                        let k = row.key();
                        last_key = Some(k);
                        if seen.contains(&row.id) {
                            continue;
                        }
                        let id = row.id;
                        if let Some((key, item)) = eval(row) {
                            seen.insert(id);
                            out.push((key, item));
                            collected += 1;
                            if collected >= probe_limit {
                                break;
                            }
                        }
                    }
                    if collected >= probe_limit
                        || fetched < SEARCH_SQL_BATCH_LIMIT
                        || last_key.is_none()
                    {
                        break;
                    }
                    batch_cursor = last_key;
                }
            }
            Ok(())
        };

        let use_fts = !self.tokens.is_empty();
        run_pass(use_fts, false)?;
        if self.mecp_candidate_scan {
            run_pass(false, true)?;
        }
        Ok(())
    }
}

fn finish_keyset_page<T>(
    mut items: Vec<(KeysetKey, T)>,
    limit: usize,
) -> (Vec<T>, Option<MessageSearchCursor>, bool) {
    items.sort_by(|a, b| {
        b.0.0
            .cmp(&a.0.0)
            .then_with(|| b.0.1.cmp(&a.0.1))
            .then_with(|| b.0.2.cmp(&a.0.2))
    });
    let has_more = items.len() > limit;
    items.truncate(limit);
    let next_cursor = if has_more {
        items.last().map(|(k, _)| MessageSearchCursor {
            sort_date_ms: k.0,
            admitted_seq: k.1,
            message_id: k.2,
        })
    } else {
        None
    };
    let hits = items.into_iter().map(|(_, item)| item).collect();
    (hits, next_cursor, has_more)
}

impl SqliteStore {
    pub fn search_conversation_page(
        &self,
        radio_id: UuidBytes,
        target: SearchConversationTarget,
        filter: &MessageSearchFilter,
        cursor: Option<MessageSearchCursor>,
        limit: usize,
        cancel: &AtomicBool,
    ) -> Result<ConversationSearchPage, StorageError> {
        let Some(q) = ParsedSearchQuery::build(filter, cursor, limit, cancel)? else {
            return Ok(ConversationSearchPage::default());
        };
        let probe = q.limit.saturating_add(1);
        let items = self.with_read_tx(|tx| {
            let mut seen = HashSet::new();
            let mut out = Vec::new();
            match target {
                SearchConversationTarget::Direct { contact_id } => {
                    q.scan_messages(
                        tx,
                        "m.contact_id = ? AND +m.radio_id = ? AND +m.channel_id IS NULL",
                        vec![
                            Value::Blob(contact_id.to_vec()),
                            Value::Blob(radio_id.to_vec()),
                        ],
                        Some("searchable_text"),
                        probe,
                        &mut seen,
                        &mut out,
                        |row| {
                            if !q.matches_row(&row, None, None) {
                                return None;
                            }
                            let key = row.key();
                            Some((
                                key,
                                ConversationSearchHitV2 {
                                    id: row.id,
                                    admitted_seq: row.admitted_seq,
                                    sort_date_ms: row.sort_date_ms,
                                    timestamp: row.timestamp,
                                    text: row.text,
                                    sender_name: None,
                                    author_key_prefix: None,
                                    is_outgoing: row.is_out,
                                },
                            ))
                        },
                    )?;
                }
                SearchConversationTarget::Channel { channel_id } => {
                    let exists: Option<(String, Vec<u8>)> = tx
                        .query_row(
                            "SELECT name, secret FROM channels WHERE id = ?1 AND radio_id = ?2 LIMIT 1;",
                            params![&channel_id[..], &radio_id[..]],
                            |r| Ok((r.get(0)?, r.get(1)?)),
                        )
                        .optional()?;
                    if exists.is_some_and(|(n, s)| !n.is_empty() || s.iter().any(|&b| b != 0)) {
                        let sql_filter =
                            format!("m.channel_id = ? AND +m.radio_id = ? {CHANNEL_UNBLOCKED_PRED}");
                        q.scan_messages(
                            tx,
                            &sql_filter,
                            vec![
                                Value::Blob(channel_id.to_vec()),
                                Value::Blob(radio_id.to_vec()),
                                Value::Blob(radio_id.to_vec()),
                                Value::Blob(radio_id.to_vec()),
                            ],
                            None,
                            probe,
                            &mut seen,
                            &mut out,
                            |row| {
                                if !q.matches_row(&row, row.sender.as_deref(), None) {
                                    return None;
                                }
                                let key = row.key();
                                let sender_name = row.display_sender(true);
                                Some((
                                    key,
                                    ConversationSearchHitV2 {
                                        id: row.id,
                                        admitted_seq: row.admitted_seq,
                                        sort_date_ms: row.sort_date_ms,
                                        timestamp: row.timestamp,
                                        text: row.text,
                                        sender_name,
                                        author_key_prefix: None,
                                        is_outgoing: row.is_out,
                                    },
                                ))
                            },
                        )?;
                    }
                }
                SearchConversationTarget::Room { room_membership_id } => {
                    let exists = query_exists(
                        tx,
                        "SELECT EXISTS(SELECT 1 FROM room_memberships WHERE id = ?1 AND radio_id = ?2);",
                        params![&room_membership_id[..], &radio_id[..]],
                    )?;
                    if exists {
                        q.scan_rooms(
                            tx,
                            radio_id,
                            &[room_membership_id],
                            probe,
                            &mut seen,
                            &mut out,
                            |row| {
                                let fallback = row.fallback_hex();
                                if !q.matches_row(&row, row.sender.as_deref(), fallback.as_deref()) {
                                    return None;
                                }
                                let key = row.key();
                                let sender_name = row.display_sender(true);
                                Some((
                                    key,
                                    ConversationSearchHitV2 {
                                        id: row.id,
                                        admitted_seq: row.admitted_seq,
                                        sort_date_ms: row.sort_date_ms,
                                        timestamp: row.timestamp,
                                        text: row.text,
                                        sender_name,
                                        author_key_prefix: row.prefix,
                                        is_outgoing: row.is_out,
                                    },
                                ))
                            },
                        )?;
                    }
                }
            }
            Ok(out)
        })?;
        let (hits, next_cursor, has_more) = finish_keyset_page(items, q.limit);
        Ok(ConversationSearchPage {
            hits,
            next_cursor,
            has_more,
        })
    }

    pub fn search_global_messages_page(
        &self,
        radio_id: Option<UuidBytes>,
        filter: &MessageSearchFilter,
        cursor: Option<MessageSearchCursor>,
        limit: usize,
        cancel: &AtomicBool,
    ) -> Result<GlobalMessageSearchPage, StorageError> {
        if !(filter.include_direct || filter.include_channels || filter.include_rooms) {
            return Ok(GlobalMessageSearchPage::default());
        }
        let Some(q) = ParsedSearchQuery::build(filter, cursor, limit, cancel)? else {
            return Ok(GlobalMessageSearchPage::default());
        };
        let probe = q.limit.saturating_add(1);
        let items = self.with_read_tx(|tx| {
            let radio_ids: Vec<UuidBytes> = match radio_id {
                Some(rid) => vec![rid],
                None => query_all(tx, "SELECT radio_id FROM radios;", [], |r| {
                    Ok(blob_uuid(r, 0)?)
                })?,
            };
            let mut seen = HashSet::new();
            let mut out = Vec::new();
            for rid in radio_ids {
                check_cancel(cancel)?;
                if filter.include_direct {
                    let contacts = fetch_contacts(tx, rid)?;
                    if !contacts.is_empty() {
                        let (sql_filter, vals) = match filter.contact_id {
                            Some(cid) => (
                                "m.contact_id = ? AND +m.radio_id = ? AND +m.channel_id IS NULL",
                                vec![Value::Blob(cid.to_vec()), Value::Blob(rid.to_vec())],
                            ),
                            None => (
                                "m.radio_id = ? AND m.channel_id IS NULL",
                                vec![Value::Blob(rid.to_vec())],
                            ),
                        };
                        q.scan_messages(
                            tx,
                            sql_filter,
                            vals,
                            Some("searchable_text"),
                            probe,
                            &mut seen,
                            &mut out,
                            |row| {
                                let cid = row.conv_id?;
                                let title = contacts.get(&cid)?.clone();
                                if !q.matches_row(&row, None, None) {
                                    return None;
                                }
                                let key = row.key();
                                Some((
                                    key,
                                    GlobalMessageSearchHitV2 {
                                        radio_id: row.radio_id,
                                        id: row.id,
                                        admitted_seq: row.admitted_seq,
                                        conversation_id: cid,
                                        conversation_kind: SearchConversationKind::Direct,
                                        conversation_title: title,
                                        sender_name: None,
                                        author_key_prefix: None,
                                        is_outgoing: row.is_out,
                                        text: row.text,
                                        sort_date_ms: row.sort_date_ms,
                                        timestamp: row.timestamp,
                                    },
                                ))
                            },
                        )?;
                    }
                }
                if filter.include_channels {
                    let channels = fetch_channels(tx, rid)?;
                    if !channels.is_empty() {
                        let (sql_filter, vals) = match filter.channel_id {
                            Some(chid) => (
                                format!(
                                    "m.channel_id = ? AND +m.radio_id = ? {CHANNEL_UNBLOCKED_PRED}"
                                ),
                                vec![
                                    Value::Blob(chid.to_vec()),
                                    Value::Blob(rid.to_vec()),
                                    Value::Blob(rid.to_vec()),
                                    Value::Blob(rid.to_vec()),
                                ],
                            ),
                            None => (
                                format!(
                                    "m.radio_id = ? AND m.channel_id IS NOT NULL {CHANNEL_UNBLOCKED_PRED}"
                                ),
                                vec![
                                    Value::Blob(rid.to_vec()),
                                    Value::Blob(rid.to_vec()),
                                    Value::Blob(rid.to_vec()),
                                ],
                            ),
                        };
                        q.scan_messages(
                            tx,
                            &sql_filter,
                            vals,
                            None,
                            probe,
                            &mut seen,
                            &mut out,
                            |row| {
                                let ch_id = row.ch_id?;
                                let title = channels.get(&ch_id)?.clone();
                                let keep = !row.is_out;
                                let sm = keep.then_some(row.sender.as_deref()).flatten();
                                if !q.matches_row(&row, sm, None) {
                                    return None;
                                }
                                let key = row.key();
                                let sender_name = row.display_sender(keep);
                                Some((
                                    key,
                                    GlobalMessageSearchHitV2 {
                                        radio_id: row.radio_id,
                                        id: row.id,
                                        admitted_seq: row.admitted_seq,
                                        conversation_id: ch_id,
                                        conversation_kind: SearchConversationKind::Channel,
                                        conversation_title: title,
                                        sender_name,
                                        author_key_prefix: None,
                                        is_outgoing: row.is_out,
                                        text: row.text,
                                        sort_date_ms: row.sort_date_ms,
                                        timestamp: row.timestamp,
                                    },
                                ))
                            },
                        )?;
                    }
                }
                if filter.include_rooms {
                    let rooms = fetch_rooms(tx, rid)?;
                    let room_ids: Vec<UuidBytes> = match filter.room_membership_id {
                        Some(rm_id) if rooms.contains_key(&rm_id) => vec![rm_id],
                        Some(_) => Vec::new(),
                        None => rooms.keys().copied().collect(),
                    };
                    if !room_ids.is_empty() {
                        q.scan_rooms(
                            tx,
                            rid,
                            &room_ids,
                            probe,
                            &mut seen,
                            &mut out,
                            |row| {
                                let sid = row.conv_id?;
                                let title = rooms.get(&sid)?.clone();
                                let fallback = row.fallback_hex();
                                if !q.matches_row(&row, row.sender.as_deref(), fallback.as_deref()) {
                                    return None;
                                }
                                let key = row.key();
                                let sender_name = row.display_sender(true);
                                Some((
                                    key,
                                    GlobalMessageSearchHitV2 {
                                        radio_id: row.radio_id,
                                        id: row.id,
                                        admitted_seq: row.admitted_seq,
                                        conversation_id: sid,
                                        conversation_kind: SearchConversationKind::Room,
                                        conversation_title: title,
                                        sender_name,
                                        author_key_prefix: row.prefix,
                                        is_outgoing: row.is_out,
                                        text: row.text,
                                        sort_date_ms: row.sort_date_ms,
                                        timestamp: row.timestamp,
                                    },
                                ))
                            },
                        )?;
                    }
                }
            }
            Ok(out)
        })?;
        let (hits, next_cursor, has_more) = finish_keyset_page(items, q.limit);
        Ok(GlobalMessageSearchPage {
            hits,
            next_cursor,
            has_more,
        })
    }
}
