use crate::backup::{
    UnlinkGuard,
    dto::{BackupModelKind, MessagePayloadKind, MessageStatus, RadioEndpoint, ReactionStatus},
    preferences::BackupUserDefaultsDto,
    serde_codecs::node_status_snapshot_key_ms,
    stage::StagedBackup,
    wire_v1_v2::{
        is_legacy_reaction_carrier, map_legacy_carrier_status, parse_legacy_reaction_carrier_text,
    },
};
use crate::channel_slots::{
    ChannelKind, canonical_channel_secret, is_empty_zero_secret_channel,
    normalize_legacy_channel_secret,
};
use crate::codec::uuid_v4::UuidBytes;
use crate::codec::uuid_v5::{
    NS_BLOCKED_SENDER, NS_DISCOVERED_NODE, NS_MESSAGE_REPEAT, NS_RADIO, NS_ROOM_MESSAGE,
    NS_TRACE_PATH, derive_blocked_channel_sender_id, derive_channel_id, derive_contact_id,
    derive_discovered_node_id, derive_message_id, derive_message_repeat_id, derive_reaction_id,
    derive_remote_admin_target_id, derive_room_membership_id, derive_room_message_id,
    derive_trace_path_id, ms_to_unix_secs_floor, outgoing_message_dedup_key,
    outgoing_room_message_dedup_key, uuid_v5_parts,
};
use crate::db::{
    SqliteStore,
    schema_indexes::{MESSAGES_FTS_TRIGGERS_DDL, ROOM_MESSAGES_FTS_TRIGGERS_DDL},
};
use crate::error::{BackupError, StorageError};
use crate::store::{
    devices::{insert_radio_endpoints_with_updated_at_tx, insert_radio_regions_with_updated_at_tx},
    diagnostics::SNAPSHOT_SELECT_COLS,
    discovered_nodes::{DISCOVERED_NODE_SELECT_COLS, MAX_DISCOVERED_NODES},
    messages::{
        MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING, MESSAGE_REPEAT_SELECT_COLS,
    },
    reactions::REACTION_SELECT_COLS,
    sync_meta::sha256_bytes,
};
use crate::{
    BackupDeviceCandidate, FloodScope, RadioIdMappingPlan,
    backup_mapping::build_radio_id_mapping_with_aliases, remap_radio_id,
};
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport,
    classify_channel_datagram_for_transport, datagram_match_window,
};
use mc1_codecs::reactions::{ReactionSummaryEntry, format_reaction_summary_entries};
use mc1_codecs::{
    PublicKey, RadioId, channel_datagram_dedup_key, channel_text_dedup_key,
    direct_message_dedup_key, format_uuid_upper, parse_uuid, zc_vcontact_public_key,
};
use meshcore::{
    ContactFlags, MAX_PATH_BYTES, MeshPath, encode_hex_lower,
    protocol_limits::MAX_USABLE_NAME_BYTES, utf8_prefix,
};
use rusqlite::{OptionalExtension, Row, Transaction, TransactionBehavior, params, types::Type};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet, hash_map::Entry};
use std::sync::atomic::{AtomicBool, Ordering};

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct PerTypeCounts {
    pub inserted: u64,
    pub merged: u64,
    pub skipped: u64,
    pub dropped: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ImportedDeviceSummary {
    pub radio_id: UuidBytes,
    pub node_name: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ImportResult {
    pub counts: BTreeMap<BackupModelKind, PerTypeCounts>,
    pub user_defaults_restored: bool,
    pub channel_slots_affected_by_import: BTreeMap<UuidBytes, BTreeSet<u8>>,
    pub restored_devices: Vec<ImportedDeviceSummary>,
}

impl Default for ImportResult {
    fn default() -> Self {
        let mut counts = BTreeMap::new();
        for kind in BackupModelKind::ALL {
            counts.insert(kind, PerTypeCounts::default());
        }
        Self {
            counts,
            user_defaults_restored: false,
            channel_slots_affected_by_import: BTreeMap::new(),
            restored_devices: Vec::new(),
        }
    }
}

impl ImportResult {
    pub fn record(
        &mut self,
        kind: BackupModelKind,
        inserted: usize,
        merged: usize,
        skipped: usize,
        dropped: usize,
    ) {
        let entry = self.counts.entry(kind).or_default();
        entry.inserted += inserted as u64;
        entry.merged += merged as u64;
        entry.skipped += skipped as u64;
        entry.dropped += dropped as u64;
    }

    pub fn total_inserted(&self) -> u64 {
        self.counts.values().map(|c| c.inserted).sum()
    }

    pub fn total_merged(&self) -> u64 {
        self.counts.values().map(|c| c.merged).sum()
    }

    pub fn total_skipped(&self) -> u64 {
        self.counts.values().map(|c| c.skipped).sum()
    }

    pub fn total_dropped(&self) -> u64 {
        self.counts.values().map(|c| c.dropped).sum()
    }

    pub fn total_restored_record_count(&self) -> u64 {
        self.total_inserted() + self.total_merged()
    }

    pub fn has_restored_changes(&self) -> bool {
        self.total_restored_record_count() != 0 || self.user_defaults_restored
    }
}

fn check_cancel(cancel: &AtomicBool) -> Result<(), BackupError> {
    if cancel.load(Ordering::Acquire) {
        return Err(BackupError::Cancelled);
    }
    Ok(())
}

fn map_staged_col_err(err: rusqlite::Error) -> BackupError {
    match err {
        rusqlite::Error::InvalidColumnType(..) => BackupError::InvalidFile,
        other => other.into(),
    }
}

fn main_blob_16(row: &Row<'_>, idx: usize) -> Result<UuidBytes, BackupError> {
    Ok(crate::db::blob_uuid(row, idx)?)
}

fn main_blob_32(row: &Row<'_>, idx: usize) -> Result<[u8; 32], BackupError> {
    let v: Vec<u8> = row.get(idx)?;
    v.try_into().map_err(|bad: Vec<u8>| {
        BackupError::Storage(StorageError::Sqlite(rusqlite::Error::InvalidColumnType(
            idx,
            format!("key32({})", bad.len()),
            Type::Blob,
        )))
    })
}

fn staged_blob_16(row: &Row<'_>, idx: usize) -> Result<UuidBytes, BackupError> {
    crate::db::blob_uuid(row, idx).map_err(map_staged_col_err)
}

fn staged_opt_blob_16(row: &Row<'_>, idx: usize) -> Result<Option<UuidBytes>, BackupError> {
    crate::db::opt_blob_uuid(row, idx).map_err(map_staged_col_err)
}

fn staged_blob_32(row: &Row<'_>, idx: usize) -> Result<[u8; 32], BackupError> {
    let v: Vec<u8> = row.get(idx)?;
    v.try_into().map_err(|_| BackupError::InvalidFile)
}

fn staged_opt_sha256(row: &Row<'_>, idx: usize) -> Result<Option<[u8; 32]>, BackupError> {
    crate::db::opt_blob_sha256(row, idx).map_err(map_staged_col_err)
}

struct CommitCtx<'a> {
    radio_map: &'a BTreeMap<RadioId, RadioId>,
    valid_radios: &'a HashSet<UuidBytes>,
    seen_radios: BTreeSet<UuidBytes>,
    cancel: &'a AtomicBool,
    result: ImportResult,
}

impl CommitCtx<'_> {
    fn check_cancel(&self) -> Result<(), BackupError> {
        check_cancel(self.cancel)
    }

    fn resolve_radio(&mut self, raw: UuidBytes) -> Option<UuidBytes> {
        let rid = remap_radio_id(self.radio_map, RadioId(raw)).0;
        if !self.valid_radios.contains(&rid) {
            return None;
        }
        self.seen_radios.insert(rid);
        Some(rid)
    }
}

fn for_each_row(
    tx: &Transaction<'_>,
    sql: &str,
    params: impl rusqlite::Params,
    mut f: impl FnMut(&Row<'_>) -> Result<(), BackupError>,
) -> Result<(), BackupError> {
    let mut stmt = tx.prepare(sql)?;
    let mut rows = stmt.query(params)?;
    while let Some(r) = rows.next()? {
        f(r)?;
    }
    Ok(())
}

fn remap_dm_contact(cid: &mut Option<UuidBytes>, contact_id_map: &HashMap<UuidBytes, UuidBytes>) {
    if let Some(old_c) = *cid
        && let Some(&new_c) = contact_id_map.get(&old_c)
    {
        *cid = Some(new_c);
    }
}

fn disambiguate_id(
    exists_stmt: &mut rusqlite::Statement<'_>,
    namespace: &UuidBytes,
    mut candidate: UuidBytes,
) -> Result<UuidBytes, BackupError> {
    let mut salt = 1u64;
    while exists_stmt.query_row([&candidate[..]], |r| r.get::<_, bool>(0))? {
        candidate = uuid_v5_parts(namespace, &[&candidate, &salt.to_be_bytes()]);
        salt = salt.wrapping_add(1);
    }
    Ok(candidate)
}

#[derive(Debug, Clone, Copy, Default)]
struct StagedReadState {
    last_read_sort_date_ms: Option<i64>,
    last_read_message_id: Option<UuidBytes>,
    has_unread_reminder: bool,
}

impl StagedReadState {
    fn merge_from(&mut self, other: Self) {
        let (next_sort, next_id) = merge_read_watermark(
            (self.last_read_sort_date_ms, self.last_read_message_id),
            (other.last_read_sort_date_ms, other.last_read_message_id),
        );
        self.has_unread_reminder = match (self.last_read_sort_date_ms, other.last_read_sort_date_ms)
        {
            (Some(a), Some(b)) if b > a => other.has_unread_reminder,
            (Some(a), Some(b)) if a > b => self.has_unread_reminder,
            (None, Some(_)) => other.has_unread_reminder,
            (Some(_), None) => self.has_unread_reminder,
            _ => self.has_unread_reminder || other.has_unread_reminder,
        };
        self.last_read_sort_date_ms = next_sort;
        self.last_read_message_id = next_id;
    }
}

fn merge_read_watermark(
    local: (Option<i64>, Option<UuidBytes>),
    staged: (Option<i64>, Option<UuidBytes>),
) -> (Option<i64>, Option<UuidBytes>) {
    match (local.0, staged.0) {
        (None, None) => (None, None),
        (Some(ls), None) => (Some(ls), local.1),
        (None, Some(ss)) => (Some(ss), staged.1),
        (Some(ls), Some(ss)) if ss > ls => (Some(ss), staged.1),
        (Some(ls), Some(ss)) if ls > ss => (Some(ls), local.1),
        (Some(s), Some(_)) => {
            let mid = match (local.1, staged.1) {
                (Some(a), Some(b)) => Some(a.max(b)),
                (Some(a), None) => Some(a),
                (None, Some(b)) => Some(b),
                (None, None) => None,
            };
            (Some(s), mid)
        }
    }
}

const BULK_FTS_REBUILD_MIN_ROWS: usize = 1_000;

const fn should_bulk_rebuild_fts(candidate_rows: usize, pre_existing_main_rows: usize) -> bool {
    candidate_rows >= BULK_FTS_REBUILD_MIN_ROWS
        && candidate_rows.saturating_mul(4) >= pre_existing_main_rows
}

fn table_row_count(tx: &Transaction<'_>, sql: &str) -> Result<usize, BackupError> {
    let n: i64 = tx.query_row(sql, [], |r| r.get(0))?;
    Ok(usize::try_from(n).unwrap_or(0))
}

fn clamp_u32(v: i64) -> u32 {
    v.clamp(0, i64::from(u32::MAX)) as u32
}

fn remap_id(map: &HashMap<UuidBytes, UuidBytes>, id: UuidBytes) -> UuidBytes {
    map.get(&id).copied().unwrap_or(id)
}

fn bump_max_date<K: Eq + std::hash::Hash>(map: &mut HashMap<K, i64>, key: K, dt: i64) {
    map.entry(key)
        .and_modify(|m| *m = (*m).max(dt))
        .or_insert(dt);
}

pub(crate) const fn room_post_sort_ms(timestamp: u32, created_at_ms: i64) -> i64 {
    if timestamp > 0 {
        let base = (timestamp as i64) * 1_000;
        if created_at_ms >= base && created_at_ms < base + 1_000 {
            created_at_ms
        } else {
            base
        }
    } else {
        created_at_ms
    }
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn fallback_incoming_message_dedup_key(
    radio_id: UuidBytes,
    contact_id: Option<UuidBytes>,
    channel_id: Option<UuidBytes>,
    wire_sender_ts: u32,
    text_type: u8,
    sender_key_prefix: Option<&[u8]>,
    sender_node_name: Option<&str>,
    text: &str,
    media_blob: Option<&[u8]>,
) -> String {
    let conv_id = contact_id.or(channel_id).unwrap_or([0u8; 16]);
    let mut hasher = Sha256::new();
    hasher.update(radio_id);
    hasher.update(conv_id);
    hasher.update(wire_sender_ts.to_be_bytes());
    hasher.update([text_type]);
    if let Some(prefix) = sender_key_prefix {
        hasher.update((prefix.len() as u32).to_be_bytes());
        hasher.update(prefix);
    }
    if let Some(sender) = sender_node_name {
        hasher.update((sender.len() as u32).to_be_bytes());
        hasher.update(sender.as_bytes());
    }
    hasher.update((text.len() as u32).to_be_bytes());
    hasher.update(text.as_bytes());
    if let Some(blob) = media_blob {
        hasher.update(blob);
    }
    let digest = hasher.finalize();
    format!("in:v1:{}", encode_hex_lower(&digest[..16]))
}

pub fn commit_staged_backup(
    store: &SqliteStore,
    mut staged: StagedBackup,
    now_unix: u32,
    local_user_defaults: Option<&mut BackupUserDefaultsDto>,
    cancel: &AtomicBool,
) -> Result<ImportResult, BackupError> {
    let staged_defaults = staged.user_defaults.take();
    let (staging_path, vfs_cleanup, _staging_lock) = staged
        .into_staging_parts()
        .ok_or(BackupError::InvalidFile)?;
    let _unlink_guard = UnlinkGuard::new(staging_path.clone(), vfs_cleanup);
    check_cancel(cancel)?;
    if store.vfs_name().is_none() && !staging_path.exists() {
        return Err(BackupError::InvalidFile);
    }
    let path_str = staging_path
        .as_os_str()
        .to_str()
        .ok_or(BackupError::InvalidFile)?;

    let mut result = store.try_with_write::<ImportResult, BackupError, _>(|conn| {
        if !conn.is_autocommit() {
            return Err(StorageError::ActiveWriteTransaction.into());
        }
        struct DetachGuard<'a>(Option<&'a mut rusqlite::Connection>);
        impl<'a> DetachGuard<'a> {
            fn conn(&mut self) -> &mut rusqlite::Connection {
                self.0.as_mut().expect("attached connection")
            }

            fn detach(mut self) -> Result<(), BackupError> {
                if let Some(conn) = self.0.take() {
                    conn.execute_batch("DETACH DATABASE staging;")?;
                }
                Ok(())
            }
        }
        impl Drop for DetachGuard<'_> {
            fn drop(&mut self) {
                if let Some(conn) = self.0.take() {
                    let _ = conn.execute_batch("DETACH DATABASE staging;");
                }
            }
        }
        conn.execute("ATTACH DATABASE ?1 AS staging;", [path_str])?;
        let mut detach_guard = DetachGuard(Some(conn));
        let val = {
            let tx = detach_guard
                .conn()
                .transaction_with_behavior(TransactionBehavior::Immediate)?;
            let val = execute_import_dag(&tx, now_unix, cancel)?;
            tx.commit()?;
            val
        };
        detach_guard.detach()?;
        Ok(val)
    })?;

    if let (Some(snapshot), Some(target)) = (staged_defaults.as_ref(), local_user_defaults) {
        result.user_defaults_restored = snapshot.restore_missing_into(target);
    }
    Ok(result)
}

fn execute_import_dag(
    tx: &Transaction<'_>,
    now_unix: u32,
    cancel: &AtomicBool,
) -> Result<ImportResult, BackupError> {
    check_cancel(cancel)?;
    let has_erase: bool = tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM main.local_pending_radio_erases);",
        [],
        |r| r.get(0),
    )?;
    if has_erase {
        return Err(StorageError::RadioErasePending.into());
    }
    let mut result = ImportResult::default();
    let (radio_plan, max_ch_by_radio, valid_radios) = commit_devices(tx, cancel, &mut result)?;
    let mut ctx = CommitCtx {
        radio_map: &radio_plan.mapping,
        valid_radios: &valid_radios,
        seen_radios: BTreeSet::new(),
        cancel,
        result,
    };

    commit_radio_key_aliases(tx, &mut ctx)?;
    commit_radio_wifi_endpoints(tx, &mut ctx)?;
    let contacts = commit_contacts_and_avatars(tx, &mut ctx, now_unix)?;
    let ch_res = commit_channels_and_dropped(tx, &mut ctx)?;
    commit_radio_channel_slots(tx, &mut ctx, &max_ch_by_radio, &ch_res)?;
    let room_memberships = commit_room_memberships(tx, &mut ctx)?;
    commit_remote_admin_targets(tx, &mut ctx)?;
    commit_media_blobs(tx, &mut ctx)?;
    let msg_out = commit_messages(tx, &mut ctx, &contacts.id_map, &contacts.valid_ids, &ch_res)?;
    commit_repeats_and_reactions(
        tx,
        &mut ctx,
        &contacts.id_map,
        &contacts.valid_ids,
        &ch_res,
        &msg_out,
    )?;
    let rm_out = commit_room_messages(
        tx,
        &mut ctx,
        &room_memberships.id_map,
        &room_memberships.all_ids,
    )?;
    reconcile_conversation_read_states_and_stats(
        tx,
        &mut ctx,
        &contacts,
        &ch_res,
        &room_memberships,
        &msg_out,
        &rm_out,
    )?;
    commit_saved_trace_paths(tx, &mut ctx)?;
    commit_blocked_senders(tx, &mut ctx)?;
    commit_text_rules_and_preferences(
        tx,
        &mut ctx,
        &contacts.id_map,
        &ch_res.by_staged_id,
        &room_memberships.id_map,
    )?;
    commit_node_snapshots(tx, &mut ctx)?;
    commit_discovered_nodes(tx, &mut ctx)?;
    if ctx.result.restored_devices.is_empty() && ctx.result.total_restored_record_count() > 0 {
        for radio_id in ctx.seen_radios {
            ctx.result.restored_devices.push(ImportedDeviceSummary {
                radio_id,
                node_name: String::new(),
            });
        }
    }
    Ok(ctx.result)
}

#[derive(Clone, Copy)]
pub(crate) struct AvatarRank {
    pub last_msg_ms: Option<i64>,
    pub last_heard: u32,
    pub last_mod: u32,
    pub id: UuidBytes,
}

pub(crate) fn avatar_outranks(lhs: AvatarRank, rhs: AvatarRank) -> bool {
    lhs.last_msg_ms
        .cmp(&rhs.last_msg_ms)
        .then_with(|| lhs.last_heard.cmp(&rhs.last_heard))
        .then_with(|| lhs.last_mod.cmp(&rhs.last_mod))
        .then_with(|| rhs.id.cmp(&lhs.id))
        .is_gt()
}

fn v_contact_keys_by_radio(
    tx: &Transaction<'_>,
) -> Result<HashMap<UuidBytes, [u8; 32]>, BackupError> {
    let mut map = HashMap::new();
    for_each_row(
        tx,
        "SELECT radio_id, public_key FROM main.radios;",
        [],
        |r| {
            let (rid, pk) = (main_blob_16(r, 0)?, r.get::<_, Vec<u8>>(1)?);
            if let Some(vk) = zc_vcontact_public_key(&pk) {
                map.insert(rid, vk);
            }
            Ok(())
        },
    )?;
    Ok(map)
}

fn load_avatar_winners(tx: &Transaction<'_>) -> Result<HashMap<Vec<u8>, i64>, BackupError> {
    let mut best: HashMap<Vec<u8>, (i64, AvatarRank)> = HashMap::new();
    for_each_row(
        tx,
        "SELECT rowid, id, public_key, last_message_date_ms, last_heard_timestamp, rf_last_modified_secs FROM staging.contacts WHERE avatar_image_data IS NOT NULL AND LENGTH(avatar_image_data) > 0 AND LENGTH(public_key) = 32 ORDER BY rowid ASC;",
        [],
        |r| {
            let rowid: i64 = r.get(0)?;
            let rank = AvatarRank {
                last_msg_ms: r.get(3)?,
                last_heard: clamp_u32(r.get::<_, Option<i64>>(4)?.unwrap_or(0)),
                last_mod: clamp_u32(r.get(5)?),
                id: staged_blob_16(r, 1)?,
            };
            let pk: Vec<u8> = r.get(2)?;
            best.entry(pk)
                .and_modify(|cur| {
                    if avatar_outranks(rank, cur.1) {
                        *cur = (rowid, rank);
                    }
                })
                .or_insert((rowid, rank));
            Ok(())
        },
    )?;
    Ok(best.into_iter().map(|(k, (rid, _))| (k, rid)).collect())
}

#[allow(clippy::type_complexity)]
fn commit_devices(
    tx: &Transaction<'_>,
    cancel: &AtomicBool,
    result: &mut ImportResult,
) -> Result<
    (
        RadioIdMappingPlan,
        HashMap<UuidBytes, u8>,
        HashSet<UuidBytes>,
    ),
    BackupError,
> {
    struct StagedDevice {
        rowid: i64,
        rid: UuidBytes,
        pk: [u8; 32],
        max_ch: u8,
        endpoints_json: String,
        regions_json: String,
        node_name: String,
        last_connected_ms: i64,
    }

    let (mut local_by_pk, mut local_aliases_by_pk, mut local_radios, mut max_ch_by_radio) = (
        BTreeMap::new(),
        BTreeMap::new(),
        BTreeSet::new(),
        HashMap::new(),
    );
    for_each_row(
        tx,
        "SELECT public_key, radio_id, max_channels FROM main.radios;",
        [],
        |r| {
            let (pk, rid, max_ch) = (
                main_blob_32(r, 0)?,
                RadioId(main_blob_16(r, 1)?),
                u8::try_from(r.get::<_, i64>(2)?.clamp(0, i64::from(u8::MAX))).unwrap_or(u8::MAX),
            );
            local_by_pk.entry(PublicKey(pk)).or_insert(rid);
            local_radios.insert(rid);
            if max_ch > 0 {
                max_ch_by_radio.entry(rid.0).or_insert(max_ch);
            }
            Ok(())
        },
    )?;
    for_each_row(
        tx,
        "SELECT public_key, radio_id FROM main.radio_key_aliases;",
        [],
        |r| {
            let (pk, rid) = (main_blob_32(r, 0)?, RadioId(main_blob_16(r, 1)?));
            local_aliases_by_pk.entry(PublicKey(pk)).or_insert(rid);
            Ok(())
        },
    )?;

    let (mut candidates, mut staging_rows) = (Vec::new(), Vec::new());
    for_each_row(
        tx,
        "SELECT rowid, radio_id, public_key, max_channels, endpoints_json, known_regions_json, node_name, last_connected_ms FROM staging.devices ORDER BY rowid ASC;",
        [],
        |r| {
            check_cancel(cancel)?;
            let (rid, pk) = (staged_blob_16(r, 1)?, staged_blob_32(r, 2)?);
            candidates.push(BackupDeviceCandidate {
                radio_id: RadioId(rid),
                public_key: PublicKey(pk),
            });
            staging_rows.push(StagedDevice {
                rowid: r.get(0)?,
                rid,
                pk,
                max_ch: u8::try_from(r.get::<_, i64>(3)?.clamp(0, i64::from(u8::MAX)))
                    .unwrap_or(u8::MAX),
                endpoints_json: r.get(4)?,
                regions_json: r.get(5)?,
                node_name: r.get(6)?,
                last_connected_ms: r.get(7)?,
            });
            Ok(())
        },
    )?;

    let plan = build_radio_id_mapping_with_aliases(
        &candidates,
        &local_by_pk,
        &local_aliases_by_pk,
        &local_radios,
    )
    .map_err(|_| BackupError::CorruptedManifest)?;

    for dev in &staging_rows {
        let local_r = remap_radio_id(&plan.mapping, RadioId(dev.rid)).0;
        if dev.max_ch > 0 {
            max_ch_by_radio.entry(local_r).or_insert(dev.max_ch);
        }
    }

    let mut valid_radios: HashSet<UuidBytes> = local_radios.iter().map(|r| r.0).collect();
    let mut insert_stmt = tx.prepare(
        "INSERT INTO main.radios (
             radio_id, public_key, node_name, firmware_version, firmware_version_string,
             manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
             spreading_factor, coding_rate, tx_power, max_tx_power, latitude, longitude,
             client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency,
             pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate,
             manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks,
             telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env,
             advert_location_policy, ocv_preset, applied_radio_preset_id, custom_ocv_array_string,
             config_updated_at_ms, user_updated_at_ms
         )
         SELECT ?1, public_key, node_name, firmware_version, firmware_version_string,
                manufacturer_name, build_date, max_contacts, max_channels, 915000, 250000,
                10, 5, 20, 20, 0.0, 0.0,
                0, 0, default_flood_scope_name, NULL,
                NULL, NULL, NULL,
                0, 0, 0, 2,
                2, 0, 0,
                0, ocv_preset, NULL, custom_ocv_array_string,
                config_updated_at_ms, user_updated_at_ms
         FROM staging.devices WHERE rowid = ?2;",
    )?;
    let mut insert_state_stmt = tx.prepare(
        "INSERT INTO main.local_radio_state (
             radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs
         )
         SELECT ?1, 'imported_unpaired', 0, last_connected_ms, last_contact_sync_secs
         FROM staging.devices WHERE rowid = ?2;",
    )?;
    let unmatched_set: HashSet<usize> = plan.unmatched_indices.iter().copied().collect();
    for &idx in &plan.unmatched_indices {
        let dev = &staging_rows[idx];
        let target_rid = remap_radio_id(&plan.mapping, RadioId(dev.rid)).0;
        let mut endpoints: Vec<RadioEndpoint> = serde_json::from_str(&dev.endpoints_json)?;
        endpoints.retain(|ep| !ep.is_bluetooth());
        let regions: Vec<String> = serde_json::from_str(&dev.regions_json)?;
        insert_stmt.execute(params![&target_rid[..], dev.rowid])?;
        insert_state_stmt.execute(params![&target_rid[..], dev.rowid])?;
        insert_radio_endpoints_with_updated_at_tx(tx, &target_rid, &endpoints, 0)?;
        insert_radio_regions_with_updated_at_tx(tx, &target_rid, &regions, 0)?;
        valid_radios.insert(target_rid);
    }

    let mut merge_ocv_stmt = tx.prepare(
        "UPDATE main.radios SET
             ocv_preset = COALESCE(main.radios.ocv_preset, s.ocv_preset),
             custom_ocv_array_string = COALESCE(main.radios.custom_ocv_array_string, s.custom_ocv_array_string),
             config_updated_at_ms = MAX(main.radios.config_updated_at_ms, s.config_updated_at_ms),
             user_updated_at_ms = MAX(main.radios.user_updated_at_ms, s.user_updated_at_ms)
         FROM staging.devices s
         WHERE main.radios.radio_id = ?1 AND s.rowid = ?2 AND (
             (main.radios.ocv_preset IS NULL AND s.ocv_preset IS NOT NULL)
             OR (main.radios.custom_ocv_array_string IS NULL AND s.custom_ocv_array_string IS NOT NULL)
         );",
    )?;
    let mut merged_matched_radios = HashSet::new();
    for (idx, dev) in staging_rows.iter().enumerate() {
        let pk_key = PublicKey(dev.pk);
        if unmatched_set.contains(&idx)
            || (!local_by_pk.contains_key(&pk_key) && !local_aliases_by_pk.contains_key(&pk_key))
        {
            continue;
        }
        let target_rid = remap_radio_id(&plan.mapping, RadioId(dev.rid)).0;
        if merge_ocv_stmt.execute(params![&target_rid[..], dev.rowid])? > 0 {
            merged_matched_radios.insert(target_rid);
        }
    }

    result.record(
        BackupModelKind::Devices,
        plan.unmatched_indices.len(),
        merged_matched_radios.len(),
        plan.duplicate_device_count,
        0,
    );

    staging_rows.sort_by(|a, b| {
        b.last_connected_ms
            .cmp(&a.last_connected_ms)
            .then_with(|| a.rowid.cmp(&b.rowid))
    });
    let mut seen_radios = HashSet::new();
    for dev in staging_rows {
        let mapped = remap_radio_id(&plan.mapping, RadioId(dev.rid)).0;
        if seen_radios.insert(mapped) {
            result.restored_devices.push(ImportedDeviceSummary {
                radio_id: mapped,
                node_name: dev.node_name,
            });
        }
    }
    Ok((plan, max_ch_by_radio, valid_radios))
}

fn commit_radio_key_aliases(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    let mut find_radio_owner =
        tx.prepare("SELECT radio_id FROM main.radios WHERE public_key = ?1 LIMIT 1;")?;
    let mut find_alias_owner =
        tx.prepare("SELECT radio_id FROM main.radio_key_aliases WHERE public_key = ?1 LIMIT 1;")?;
    let mut upsert = tx.prepare(
        "INSERT INTO main.radio_key_aliases (public_key, radio_id, recorded_at_ms)
         VALUES (?1, ?2, ?3)
         ON CONFLICT(public_key) DO UPDATE SET
             recorded_at_ms = MAX(main.radio_key_aliases.recorded_at_ms, excluded.recorded_at_ms)
         WHERE main.radio_key_aliases.radio_id = excluded.radio_id;",
    )?;
    for_each_row(
        tx,
        "SELECT public_key, radio_id, recorded_at_ms FROM staging.radio_key_aliases ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let pk: Vec<u8> = r.get(0)?;
            if pk.len() != 32 {
                return Ok(());
            }
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 1)?) else {
                return Ok(());
            };
            let recorded_at_ms: i64 = r.get(2)?;
            if let Some(owner) = find_radio_owner
                .query_row([pk.as_slice()], |x| crate::db::blob_uuid(x, 0))
                .optional()?
                && owner != rid
            {
                return Ok(());
            }
            if let Some(owner) = find_alias_owner
                .query_row([pk.as_slice()], |x| crate::db::blob_uuid(x, 0))
                .optional()?
                && owner != rid
            {
                return Ok(());
            }
            upsert.execute(params![pk.as_slice(), &rid[..], recorded_at_ms])?;
            Ok(())
        },
    )
}

fn commit_radio_wifi_endpoints(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    let mut upsert = tx.prepare(
        "INSERT INTO main.radio_wifi_endpoints (
             radio_id, host, host_norm, port, display_name, sort_order, updated_at_ms
         ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
         ON CONFLICT(radio_id, host_norm, port) DO UPDATE SET
             display_name = COALESCE(main.radio_wifi_endpoints.display_name, excluded.display_name),
             updated_at_ms = MAX(main.radio_wifi_endpoints.updated_at_ms, excluded.updated_at_ms);",
    )?;
    for_each_row(
        tx,
        "SELECT radio_id, host, host_norm, port, display_name, sort_order, updated_at_ms
         FROM staging.radio_wifi_endpoints ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 0)?) else {
                return Ok(());
            };
            let host: String = r.get(1)?;
            let raw_norm: String = r.get(2)?;
            let host_norm = if raw_norm.trim().is_empty() {
                host.trim().to_lowercase()
            } else {
                raw_norm.trim().to_lowercase()
            };
            if host_norm.is_empty() {
                return Ok(());
            }
            let port: i64 = r.get(3)?;
            if !(0..=65535).contains(&port) {
                return Ok(());
            }
            let display_name: Option<String> = r.get(4)?;
            let sort_order: i64 = r.get(5)?;
            let updated_at_ms: i64 = r.get(6)?;
            upsert.execute(params![
                &rid[..],
                &host,
                &host_norm,
                port,
                display_name.as_deref(),
                sort_order,
                updated_at_ms,
            ])?;
            Ok(())
        },
    )
}

fn read_admitted_seq_high_water_tx(tx: &Transaction<'_>) -> Result<i64, BackupError> {
    Ok(tx
        .query_row(
            "SELECT high_water FROM main.local_admitted_seq_counter WHERE singleton = 1;",
            [],
            |r| r.get(0),
        )
        .optional()?
        .unwrap_or(0))
}

fn bump_admitted_seq_high_water_tx(
    tx: &Transaction<'_>,
    high_water: i64,
) -> Result<(), BackupError> {
    tx.execute(
        "INSERT INTO main.local_admitted_seq_counter (singleton, high_water) VALUES (1, ?1)
         ON CONFLICT(singleton) DO UPDATE SET high_water = MAX(high_water, excluded.high_water);",
        [high_water],
    )?;
    Ok(())
}

struct CommittedRoomMemberships {
    id_map: HashMap<UuidBytes, UuidBytes>,
    all_ids: HashSet<UuidBytes>,
    staged_read_state: HashMap<UuidBytes, StagedReadState>,
    touched_ids: BTreeSet<UuidBytes>,
}

struct CommittedContacts {
    id_map: HashMap<UuidBytes, UuidBytes>,
    valid_ids: HashSet<UuidBytes>,
    staged_read_state: HashMap<UuidBytes, StagedReadState>,
    touched_ids: BTreeSet<UuidBytes>,
}

fn commit_room_memberships(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<CommittedRoomMemberships, BackupError> {
    let mut exists_id =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.room_memberships WHERE id = ?1);")?;
    let mut find_id = tx.prepare(
        "SELECT id FROM main.room_memberships WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;",
    )?;
    let mut ins = tx.prepare(
        "INSERT INTO main.room_memberships (
             id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value,
             last_connected_ms, unread_count, notification_level, is_pinned, last_message_date_ms,
             text_rules_override, user_updated_at_ms
         )
         SELECT ?3, ?2, public_key, name, latitude, longitude, permission_level_raw_value,
                last_connected_ms, unread_count, notification_level, is_pinned, last_message_date_ms,
                text_rules_override, user_updated_at_ms
         FROM staging.room_memberships WHERE rowid = ?1;",
    )?;
    let mut upd = tx.prepare(
        "UPDATE main.room_memberships SET
             unread_count = MAX(main.room_memberships.unread_count, s.unread_count),
             notification_level = CASE WHEN main.room_memberships.notification_level = 2 AND s.notification_level != 2 THEN s.notification_level ELSE main.room_memberships.notification_level END,
             is_pinned = CASE WHEN s.is_pinned != 0 THEN 1 ELSE main.room_memberships.is_pinned END,
             permission_level_raw_value = MAX(main.room_memberships.permission_level_raw_value, s.permission_level_raw_value),
             last_connected_ms = CASE WHEN s.last_connected_ms IS NOT NULL AND (main.room_memberships.last_connected_ms IS NULL OR main.room_memberships.last_connected_ms < s.last_connected_ms) THEN s.last_connected_ms ELSE main.room_memberships.last_connected_ms END,
             last_message_date_ms = CASE WHEN s.last_message_date_ms IS NOT NULL AND (main.room_memberships.last_message_date_ms IS NULL OR main.room_memberships.last_message_date_ms < s.last_message_date_ms) THEN s.last_message_date_ms ELSE main.room_memberships.last_message_date_ms END,
             text_rules_override = COALESCE(main.room_memberships.text_rules_override, s.text_rules_override),
             user_updated_at_ms = MAX(main.room_memberships.user_updated_at_ms, s.user_updated_at_ms)
         FROM staging.room_memberships s
         WHERE main.room_memberships.id = ?1 AND s.rowid = ?2 AND (
             main.room_memberships.unread_count < s.unread_count
             OR (main.room_memberships.notification_level = 2 AND s.notification_level != 2)
             OR (main.room_memberships.is_pinned = 0 AND s.is_pinned != 0)
             OR main.room_memberships.permission_level_raw_value < s.permission_level_raw_value
             OR (s.last_connected_ms IS NOT NULL AND (main.room_memberships.last_connected_ms IS NULL OR main.room_memberships.last_connected_ms < s.last_connected_ms))
             OR (s.last_message_date_ms IS NOT NULL AND (main.room_memberships.last_message_date_ms IS NULL OR main.room_memberships.last_message_date_ms < s.last_message_date_ms))
             OR (main.room_memberships.text_rules_override IS NULL AND s.text_rules_override IS NOT NULL)
         );",
    )?;
    let mut upsert_cursor = tx.prepare(
        "INSERT INTO main.local_room_sync_cursors (room_membership_id, last_sync_timestamp_secs)
         VALUES (?1, ?2)
         ON CONFLICT(room_membership_id) DO UPDATE SET
             last_sync_timestamp_secs = MAX(main.local_room_sync_cursors.last_sync_timestamp_secs, excluded.last_sync_timestamp_secs)
         WHERE excluded.last_sync_timestamp_secs > main.local_room_sync_cursors.last_sync_timestamp_secs;",
    )?;

    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    let (mut id_map, mut all_ids, mut staged_read_state, mut touched_ids) = (
        HashMap::new(),
        HashSet::new(),
        HashMap::new(),
        BTreeSet::new(),
    );
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, public_key, last_read_sort_date_ms, last_read_message_id, has_unread_reminder, last_sync_timestamp_secs
         FROM staging.room_memberships ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let bid = staged_blob_16(r, 1)?;
            let staged_rid = staged_blob_16(r, 2)?;
            let pk: Vec<u8> = r.get(3)?;
            let Some(rid) = ctx.resolve_radio(staged_rid) else {
                skipped += 1;
                return Ok(());
            };
            let read_state = StagedReadState {
                last_read_sort_date_ms: r.get(4)?,
                last_read_message_id: staged_opt_blob_16(r, 5)?,
                has_unread_reminder: r.get(6)?,
            };
            let sync_cursor_secs = clamp_u32(r.get::<_, i64>(7)?);

            let loc_id = if let Some(existing_id) = find_id
                .query_row(params![&rid[..], &pk], |x| crate::db::blob_uuid(x, 0))
                .optional()?
            {
                let mut changed = upd.execute(params![&existing_id[..], rowid])? > 0;
                if sync_cursor_secs > 0
                    && upsert_cursor.execute(params![&existing_id[..], i64::from(sync_cursor_secs)])?
                        > 0
                {
                    changed = true;
                }
                if changed {
                    merged += 1;
                } else {
                    skipped += 1;
                }
                existing_id
            } else {
                let candidate = if rid == staged_rid
                    && !exists_id.query_row([&bid[..]], |x| x.get::<_, bool>(0))?
                {
                    bid
                } else {
                    let derived = derive_room_membership_id(&rid, &pk);
                    disambiguate_id(&mut exists_id, &crate::codec::uuid_v5::NS_ROOM, derived)?
                };
                ins.execute(params![rowid, &rid[..], &candidate[..]])?;
                if sync_cursor_secs > 0 {
                    upsert_cursor.execute(params![&candidate[..], i64::from(sync_cursor_secs)])?;
                }
                inserted += 1;
                candidate
            };

            all_ids.insert(loc_id);
            touched_ids.insert(loc_id);
            if read_state.last_read_sort_date_ms.is_some() || read_state.has_unread_reminder {
                staged_read_state
                    .entry(loc_id)
                    .and_modify(|s: &mut StagedReadState| s.merge_from(read_state))
                    .or_insert(read_state);
            }
            if loc_id != bid {
                id_map.insert(bid, loc_id);
            }
            Ok(())
        },
    )?;
    ctx.result.record(
        BackupModelKind::RoomMemberships,
        inserted,
        merged,
        skipped,
        0,
    );
    Ok(CommittedRoomMemberships {
        id_map,
        all_ids,
        staged_read_state,
        touched_ids,
    })
}

fn commit_remote_admin_targets(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    let mut exists_id =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.remote_admin_targets WHERE id = ?1);")?;
    let mut find_id = tx.prepare(
        "SELECT id FROM main.remote_admin_targets WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;",
    )?;
    let mut ins = tx.prepare(
        "INSERT INTO main.remote_admin_targets (
             id, radio_id, public_key, name, role_raw_value, latitude, longitude,
             permission_level_raw_value, last_connected_ms, updated_at_ms
         )
         SELECT ?3, ?2, public_key, name, role_raw_value, latitude, longitude,
                permission_level_raw_value, last_connected_ms, updated_at_ms
         FROM staging.remote_admin_targets WHERE rowid = ?1;",
    )?;
    let mut upd = tx.prepare(
        "UPDATE main.remote_admin_targets SET
             permission_level_raw_value = MAX(main.remote_admin_targets.permission_level_raw_value, s.permission_level_raw_value),
             last_connected_ms = CASE WHEN s.last_connected_ms IS NOT NULL AND (main.remote_admin_targets.last_connected_ms IS NULL OR main.remote_admin_targets.last_connected_ms < s.last_connected_ms) THEN s.last_connected_ms ELSE main.remote_admin_targets.last_connected_ms END,
             updated_at_ms = MAX(main.remote_admin_targets.updated_at_ms, s.updated_at_ms)
         FROM staging.remote_admin_targets s
         WHERE main.remote_admin_targets.id = ?1 AND s.rowid = ?2 AND (
             main.remote_admin_targets.permission_level_raw_value < s.permission_level_raw_value
             OR (s.last_connected_ms IS NOT NULL AND (main.remote_admin_targets.last_connected_ms IS NULL OR main.remote_admin_targets.last_connected_ms < s.last_connected_ms))
         );",
    )?;

    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, public_key FROM staging.remote_admin_targets ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let bid = staged_blob_16(r, 1)?;
            let staged_rid = staged_blob_16(r, 2)?;
            let pk: Vec<u8> = r.get(3)?;
            let Some(rid) = ctx.resolve_radio(staged_rid) else {
                skipped += 1;
                return Ok(());
            };
            if let Some(loc_id) = find_id
                .query_row(params![&rid[..], &pk], |x| crate::db::blob_uuid(x, 0))
                .optional()?
            {
                if upd.execute(params![&loc_id[..], rowid])? > 0 {
                    merged += 1;
                } else {
                    skipped += 1;
                }
            } else {
                let target_id = if rid == staged_rid
                    && !exists_id.query_row([&bid[..]], |x| x.get::<_, bool>(0))?
                {
                    bid
                } else {
                    let derived = derive_remote_admin_target_id(&rid, &pk);
                    disambiguate_id(&mut exists_id, &crate::codec::uuid_v5::NS_ADMIN, derived)?
                };
                ins.execute(params![rowid, &rid[..], &target_id[..]])?;
                inserted += 1;
            }
            Ok(())
        },
    )?;
    ctx.result.record(
        BackupModelKind::RemoteAdminTargets,
        inserted,
        merged,
        skipped,
        0,
    );
    Ok(())
}

const LAST_HEARD_CLAMP_WINDOW_SECONDS: u32 = 300;

fn commit_contacts_and_avatars(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    now_unix: u32,
) -> Result<CommittedContacts, BackupError> {
    let v_keys = v_contact_keys_by_radio(tx)?;
    let avatar_winners = load_avatar_winners(tx)?;
    let mut valid_ids = HashSet::new();
    for_each_row(tx, "SELECT id FROM main.contacts;", [], |r| {
        valid_ids.insert(main_blob_16(r, 0)?);
        Ok(())
    })?;
    let mut exists_id = tx.prepare("SELECT EXISTS(SELECT 1 FROM main.contacts WHERE id = ?1);")?;
    let mut find_id = tx
        .prepare("SELECT id FROM main.contacts WHERE radio_id = ?1 AND public_key = ?2 LIMIT 1;")?;
    let mut ins = tx.prepare(
        "INSERT INTO main.contacts (
             id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path,
             last_advert_timestamp, latitude, longitude, rf_last_modified_secs,
             last_heard_timestamp, nickname, is_blocked, is_muted, is_pinned, last_message_date_ms,
             unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, is_my_node,
             my_node_firmware_version, text_rules_override, user_updated_at_ms
         )
         SELECT ?6, ?2, public_key, name, type_raw_value, ?3, out_path_length, out_path,
                last_advert_timestamp, latitude, longitude, rf_last_modified_secs,
                ?4, nickname, is_blocked, is_muted, is_pinned, last_message_date_ms,
                unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, ?5,
                my_node_firmware_version, text_rules_override, user_updated_at_ms
         FROM staging.contacts WHERE rowid = ?1;",
    )?;
    let mut upd = tx.prepare(
        "UPDATE main.contacts SET
             nickname = COALESCE(main.contacts.nickname, s.nickname),
             is_blocked = CASE WHEN s.is_blocked != 0 THEN 1 ELSE main.contacts.is_blocked END,
             is_muted = CASE WHEN s.is_muted != 0 THEN 1 ELSE main.contacts.is_muted END,
             flags = CASE WHEN (s.is_favorite != 0 OR (s.flags & ?5) != 0) THEN (main.contacts.flags | ?5) ELSE main.contacts.flags END,
             is_pinned = CASE WHEN s.is_pinned != 0 THEN 1 ELSE main.contacts.is_pinned END,
             last_message_date_ms = CASE WHEN s.last_message_date_ms IS NOT NULL AND (main.contacts.last_message_date_ms IS NULL OR main.contacts.last_message_date_ms < s.last_message_date_ms) THEN s.last_message_date_ms ELSE main.contacts.last_message_date_ms END,
             unread_count = MAX(main.contacts.unread_count, s.unread_count),
             unread_mention_count = MAX(main.contacts.unread_mention_count, s.unread_mention_count),
             ocv_preset = COALESCE(main.contacts.ocv_preset, s.ocv_preset),
             custom_ocv_array_string = COALESCE(main.contacts.custom_ocv_array_string, s.custom_ocv_array_string),
             is_my_node = CASE WHEN ?4 != 0 THEN 0 WHEN s.is_my_node != 0 THEN 1 ELSE main.contacts.is_my_node END,
             my_node_firmware_version = COALESCE(main.contacts.my_node_firmware_version, s.my_node_firmware_version),
             last_heard_timestamp = MAX(main.contacts.last_heard_timestamp, ?3),
             text_rules_override = COALESCE(main.contacts.text_rules_override, s.text_rules_override),
             user_updated_at_ms = MAX(main.contacts.user_updated_at_ms, s.user_updated_at_ms)
         FROM staging.contacts s
         WHERE main.contacts.id = ?1 AND s.rowid = ?2 AND (
             (main.contacts.nickname IS NULL AND s.nickname IS NOT NULL)
             OR (main.contacts.is_blocked = 0 AND s.is_blocked != 0)
             OR (main.contacts.is_muted = 0 AND s.is_muted != 0)
             OR ((main.contacts.flags & ?5) = 0 AND (s.is_favorite != 0 OR (s.flags & ?5) != 0))
             OR (main.contacts.is_pinned = 0 AND s.is_pinned != 0)
             OR (s.last_message_date_ms IS NOT NULL AND (main.contacts.last_message_date_ms IS NULL OR main.contacts.last_message_date_ms < s.last_message_date_ms))
             OR main.contacts.unread_count < s.unread_count
             OR main.contacts.unread_mention_count < s.unread_mention_count
             OR (main.contacts.ocv_preset IS NULL AND s.ocv_preset IS NOT NULL)
             OR (main.contacts.custom_ocv_array_string IS NULL AND s.custom_ocv_array_string IS NOT NULL)
             OR (?4 != 0 AND main.contacts.is_my_node != 0)
             OR (?4 = 0 AND main.contacts.is_my_node = 0 AND s.is_my_node != 0)
             OR (main.contacts.my_node_firmware_version IS NULL AND s.my_node_firmware_version IS NOT NULL)
             OR main.contacts.last_heard_timestamp < ?3
             OR (main.contacts.text_rules_override IS NULL AND s.text_rules_override IS NOT NULL)
         );",
    )?;
    let mut sel_avatar = tx.prepare(
        "SELECT avatar_image_data, avatar_updated_at_ms FROM staging.contacts WHERE rowid = ?1;",
    )?;
    let mut ins_avatar = tx.prepare(
        "INSERT OR IGNORE INTO main.contact_avatars (public_key, image_sha256, updated_at_ms, image_data)
         VALUES (?1, ?2, ?3, ?4);",
    )?;

    let cli_mask = i64::from(ContactFlags::REMOTE_CLI_ALLOWED.0);
    let fav_bit = i64::from(ContactFlags::FAVORITE.0);
    let upper_heard = now_unix.saturating_add(LAST_HEARD_CLAMP_WINDOW_SECONDS);
    let now_ms = i64::from(now_unix) * 1_000;
    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    let (mut contact_id_map, mut staged_read_state, mut touched_ids) =
        (HashMap::new(), HashMap::new(), BTreeSet::new());
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, public_key, flags, last_heard_timestamp, is_my_node, is_favorite,
                last_read_sort_date_ms, last_read_message_id, has_unread_reminder
         FROM staging.contacts ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let bid = staged_blob_16(r, 1)?;
            let staged_rid = staged_blob_16(r, 2)?;
            let pk: Vec<u8> = r.get(3)?;
            let Some(rid) = ctx.resolve_radio(staged_rid) else {
                skipped += 1;
                return Ok(());
            };
            let b_flags: i64 = r.get(4)?;
            let b_heard: u32 = r
                .get::<_, Option<i64>>(5)?
                .map_or(0u32, |v| clamp_u32(v).min(upper_heard));
            let b_is_my_node: bool = r.get(6)?;
            let b_is_favorite: bool = r.get(7)?;
            let read_state = StagedReadState {
                last_read_sort_date_ms: r.get(8)?,
                last_read_message_id: staged_opt_blob_16(r, 9)?,
                has_unread_reminder: r.get(10)?,
            };
            let merged_flags = (b_flags | if b_is_favorite { fav_bit } else { 0 }) & !cli_mask;
            let is_v = v_keys
                .get(&rid)
                .is_some_and(|vk| vk.as_slice() == pk.as_slice());
            let mut try_insert_avatar = || -> Result<bool, BackupError> {
                if pk.len() == 32
                    && let Some(&win_rowid) = avatar_winners.get(&pk)
                    && let Some((Some(img_bytes), av_updated_ms)) = sel_avatar
                        .query_row([win_rowid], |x| {
                            Ok((x.get::<_, Option<Vec<u8>>>(0)?, x.get::<_, Option<i64>>(1)?))
                        })
                        .optional()?
                    && !img_bytes.is_empty()
                {
                    let sha = sha256_bytes(&img_bytes);
                    let updated_ms = av_updated_ms.unwrap_or(now_ms);
                    return Ok(ins_avatar.execute(params![
                        pk.as_slice(),
                        &sha[..],
                        updated_ms,
                        &img_bytes
                    ])? > 0);
                }
                Ok(false)
            };

            let loc_id = if let Some(existing_id) = find_id
                .query_row(params![&rid[..], &pk], |x| crate::db::blob_uuid(x, 0))
                .optional()?
            {
                let changed = upd.execute(params![
                    &existing_id[..],
                    rowid,
                    i64::from(b_heard),
                    is_v,
                    fav_bit
                ])? > 0;
                if try_insert_avatar()? || changed {
                    merged += 1;
                } else {
                    skipped += 1;
                }
                existing_id
            } else {
                let target_id = if rid == staged_rid
                    && !exists_id.query_row([&bid[..]], |x| x.get::<_, bool>(0))?
                {
                    bid
                } else {
                    let derived = derive_contact_id(&rid, &pk);
                    disambiguate_id(&mut exists_id, &crate::codec::uuid_v5::NS_CONTACT, derived)?
                };
                ins.execute(params![
                    rowid,
                    &rid[..],
                    merged_flags,
                    i64::from(b_heard),
                    !is_v && b_is_my_node,
                    &target_id[..],
                ])?;
                let _ = try_insert_avatar()?;
                inserted += 1;
                target_id
            };

            valid_ids.insert(loc_id);
            touched_ids.insert(loc_id);
            if read_state.last_read_sort_date_ms.is_some() || read_state.has_unread_reminder {
                staged_read_state
                    .entry(loc_id)
                    .and_modify(|s: &mut StagedReadState| s.merge_from(read_state))
                    .or_insert(read_state);
            }
            if loc_id != bid {
                contact_id_map.insert(bid, loc_id);
            }
            Ok(())
        },
    )?;

    ctx.result
        .record(BackupModelKind::Contacts, inserted, merged, skipped, 0);
    Ok(CommittedContacts {
        id_map: contact_id_map,
        valid_ids,
        staged_read_state,
        touched_ids,
    })
}

#[derive(Default)]
struct StagedChannelResolution {
    by_staged_id: HashMap<(UuidBytes, UuidBytes), UuidBytes>,
    by_legacy_slot: HashMap<(UuidBytes, u8), UuidBytes>,
    staged_read_state: HashMap<UuidBytes, StagedReadState>,
    touched_ids: BTreeSet<UuidBytes>,
}

fn commit_channels_and_dropped(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<StagedChannelResolution, BackupError> {
    struct ChMeta {
        id: UuidBytes,
        rid: UuidBytes,
        staged_rid: UuidBytes,
        raw_rid: UuidBytes,
        legacy_idx: Option<u8>,
        name: String,
        secret: Vec<u8>,
        last_msg_ms: Option<i64>,
        unread: i64,
        mention: i64,
        notif: i64,
        pinned: bool,
        flood_scope: FloodScope,
        text_rules_override: Option<String>,
        user_updated_at_ms: i64,
        read_state: StagedReadState,
    }

    let (mut staged, mut staged_radios) = (Vec::new(), HashSet::new());
    let mut skipped_orphan_radios = 0usize;
    for_each_row(
        tx,
        "SELECT rowid, radio_id, raw_radio_id, id, name, secret, last_message_date_ms, unread_count,
                unread_mention_count, notification_level, is_pinned, flood_scope, legacy_channel_index,
                text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id,
                has_unread_reminder
         FROM staging.channels ORDER BY rowid ASC;",
        [],
        |r| {
            let staged_rid = staged_blob_16(r, 1)?;
            let raw_rid = staged_blob_16(r, 2)?;
            let Some(rid) = ctx.resolve_radio(staged_rid) else {
                skipped_orphan_radios += 1;
                return Ok(());
            };
            staged_radios.insert(rid);
            let scope_raw: String = r.get(11)?;
            let flood_scope = FloodScope::from_sql_str(&scope_raw)?;
            staged.push((
                r.get::<_, i64>(0)?,
                ChMeta {
                    id: staged_blob_16(r, 3)?,
                    rid,
                    staged_rid,
                    raw_rid,
                    legacy_idx: r.get::<_, Option<i64>>(12)?.map(|v| v as u8),
                    name: r.get(4)?,
                    secret: r.get(5)?,
                    last_msg_ms: r.get(6)?,
                    unread: r.get(7)?,
                    mention: r.get(8)?,
                    notif: r.get(9)?,
                    pinned: r.get(10)?,
                    flood_scope,
                    text_rules_override: r.get(13)?,
                    user_updated_at_ms: r.get(14)?,
                    read_state: StagedReadState {
                        last_read_sort_date_ms: r.get(15)?,
                        last_read_message_id: staged_opt_blob_16(r, 16)?,
                        has_unread_reminder: r.get(17)?,
                    },
                },
            ));
            Ok(())
        },
    )?;
    if staged.is_empty() {
        if skipped_orphan_radios > 0 {
            ctx.result
                .record(BackupModelKind::Channels, 0, 0, skipped_orphan_radios, 0);
        }
        return Ok(StagedChannelResolution::default());
    }
    staged.sort_by_key(|(rowid, c)| (c.rid, c.legacy_idx, *rowid));

    let (mut by_secret, mut locals, mut used_ids) = (HashMap::new(), Vec::new(), HashSet::new());
    for_each_row(
        tx,
        "SELECT id, radio_id, name, canonical_secret, last_message_date_ms, unread_count,
                unread_mention_count, notification_level, is_pinned, flood_scope,
                text_rules_override, user_updated_at_ms
         FROM main.channels;",
        [],
        |r| {
            let id = main_blob_16(r, 0)?;
            used_ids.insert(id);
            let rid = main_blob_16(r, 1)?;
            if !staged_radios.contains(&rid) {
                return Ok(());
            }
            let scope_raw: String = r.get(9)?;
            let flood_scope = FloodScope::from_sql_str(&scope_raw)?;
            let secret: Vec<u8> = r.get(3)?;
            let pos = locals.len();
            by_secret.insert((rid, canonical_channel_secret(&secret).to_vec()), pos);
            locals.push(ChMeta {
                id,
                rid,
                staged_rid: rid,
                raw_rid: rid,
                legacy_idx: None,
                name: r.get(2)?,
                secret,
                last_msg_ms: r.get(4)?,
                unread: r.get(5)?,
                mention: r.get(6)?,
                notif: r.get(7)?,
                pinned: r.get(8)?,
                flood_scope,
                text_rules_override: r.get(10)?,
                user_updated_at_ms: r.get(11)?,
                read_state: StagedReadState::default(),
            });
            Ok(())
        },
    )?;

    let mut upd = tx.prepare(
        "UPDATE main.channels
         SET last_message_date_ms = ?2, unread_count = ?3, unread_mention_count = ?4,
             notification_level = ?5, is_pinned = ?6, flood_scope = ?7,
             text_rules_override = ?8, user_updated_at_ms = ?9
         WHERE id = ?1;",
    )?;
    let mut ins = tx.prepare(
        "INSERT INTO main.channels (
             id, radio_id, name, secret, canonical_secret, kind, last_message_date_ms,
             unread_count, unread_mention_count, notification_level, is_pinned, flood_scope,
             text_rules_override, user_updated_at_ms
         )
         SELECT ?1, ?2, name, ?4, ?4, ?5, last_message_date_ms, unread_count,
                unread_mention_count, notification_level, is_pinned, flood_scope,
                text_rules_override, user_updated_at_ms
         FROM staging.channels WHERE rowid = ?3;",
    )?;

    let (mut inserted, mut merged, mut skipped, mut dropped) =
        (0usize, 0usize, skipped_orphan_radios, 0usize);
    let mut res = StagedChannelResolution::default();
    for (rowid, mut c) in staged {
        ctx.check_cancel()?;
        if is_empty_zero_secret_channel(&c.name, &c.secret) {
            dropped += 1;
            continue;
        }
        let staged_id = c.id;
        let norm_secret = normalize_legacy_channel_secret(&c.name, &c.secret, c.legacy_idx);
        let kind = ChannelKind::classify(&c.name, &norm_secret);
        let matched = by_secret.get(&(c.rid, norm_secret.clone())).copied();
        if let Some(pos) = matched {
            let loc = &mut locals[pos];
            let mut changed = false;
            if let Some(bd) = c.last_msg_ms
                && loc.last_msg_ms.is_none_or(|ld| ld < bd)
            {
                (loc.last_msg_ms, changed) = (Some(bd), true);
            }
            if c.unread > loc.unread {
                (loc.unread, changed) = (c.unread, true);
            }
            if c.mention > loc.mention {
                (loc.mention, changed) = (c.mention, true);
            }
            if loc.notif == 2 && c.notif != 2 {
                (loc.notif, changed) = (c.notif, true);
            }
            if c.pinned && !loc.pinned {
                (loc.pinned, changed) = (true, true);
            }
            if loc.flood_scope == FloodScope::Inherit && c.flood_scope != FloodScope::Inherit {
                loc.flood_scope = c.flood_scope.clone();
                changed = true;
            }
            if loc.text_rules_override.is_none() && c.text_rules_override.is_some() {
                loc.text_rules_override = c.text_rules_override.clone();
                changed = true;
            }
            let next_updated = loc.user_updated_at_ms.max(c.user_updated_at_ms);
            loc.user_updated_at_ms = next_updated;
            if changed {
                let flood_scope_sql = loc.flood_scope.to_sql_string();
                upd.execute(params![
                    &loc.id[..],
                    loc.last_msg_ms,
                    loc.unread,
                    loc.mention,
                    loc.notif,
                    loc.pinned,
                    &flood_scope_sql,
                    loc.text_rules_override.as_deref(),
                    loc.user_updated_at_ms,
                ])?;
                merged += 1;
            } else {
                skipped += 1;
            }
            res.touched_ids.insert(loc.id);
            if c.read_state.last_read_sort_date_ms.is_some() || c.read_state.has_unread_reminder {
                res.staged_read_state
                    .entry(loc.id)
                    .and_modify(|s| s.merge_from(c.read_state))
                    .or_insert(c.read_state);
            }
            res.by_staged_id.insert((c.staged_rid, staged_id), loc.id);
            if let Some(idx) = c.legacy_idx {
                res.by_legacy_slot.insert((c.raw_rid, idx), loc.id);
            }
            continue;
        }
        let mut target_id = if c.rid == c.staged_rid && !used_ids.contains(&staged_id) {
            staged_id
        } else {
            derive_channel_id(&c.rid, &norm_secret)
        };
        let mut salt = 1u64;
        while !used_ids.insert(target_id) {
            target_id = uuid_v5_parts(
                &crate::codec::uuid_v5::NS_CHANNEL,
                &[&target_id, &salt.to_be_bytes()],
            );
            salt = salt.wrapping_add(1);
        }
        ins.execute(params![
            &target_id[..],
            &c.rid[..],
            rowid,
            norm_secret.as_slice(),
            kind.as_sql_str()
        ])?;
        let pos = locals.len();
        by_secret.insert((c.rid, norm_secret.clone()), pos);
        res.touched_ids.insert(target_id);
        if c.read_state.last_read_sort_date_ms.is_some() || c.read_state.has_unread_reminder {
            res.staged_read_state.insert(target_id, c.read_state);
        }
        res.by_staged_id
            .insert((c.staged_rid, staged_id), target_id);
        if let Some(idx) = c.legacy_idx {
            res.by_legacy_slot.insert((c.raw_rid, idx), target_id);
        }
        c.id = target_id;
        c.secret = norm_secret;
        locals.push(c);
        inserted += 1;
    }
    ctx.result.record(
        BackupModelKind::Channels,
        inserted,
        merged,
        skipped,
        dropped,
    );
    Ok(res)
}

fn commit_radio_channel_slots(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    max_ch_by_radio: &HashMap<UuidBytes, u8>,
    ch_res: &StagedChannelResolution,
) -> Result<(), BackupError> {
    let mut occupied_slots: HashSet<(UuidBytes, u8)> = HashSet::new();
    let mut slotted_channels: HashSet<(UuidBytes, UuidBytes)> = HashSet::new();
    for_each_row(
        tx,
        "SELECT radio_id, slot_index, channel_id FROM main.radio_channel_slots;",
        [],
        |r| {
            let rid = main_blob_16(r, 0)?;
            let slot_index = u8::try_from(r.get::<_, i64>(1)?).unwrap_or(u8::MAX);
            let ch_id = main_blob_16(r, 2)?;
            occupied_slots.insert((rid, slot_index));
            slotted_channels.insert((rid, ch_id));
            Ok(())
        },
    )?;

    let mut ch_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.channels WHERE id = ?1 AND radio_id = ?2);")?;
    let mut ins = tx.prepare(
        "INSERT INTO main.radio_channel_slots (radio_id, slot_index, channel_id, updated_at_ms)
         VALUES (?1, ?2, ?3, ?4);",
    )?;

    for_each_row(
        tx,
        "SELECT radio_id, slot_index, channel_id, updated_at_ms
         FROM staging.radio_channel_slots ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let staged_rid = staged_blob_16(r, 0)?;
            let Some(resolved_rid) = ctx.resolve_radio(staged_rid) else {
                return Ok(());
            };
            let raw_slot: i64 = r.get(1)?;
            let Ok(slot_index) = u8::try_from(raw_slot) else {
                return Ok(());
            };
            if let Some(&max_ch) = max_ch_by_radio.get(&resolved_rid)
                && slot_index >= max_ch
            {
                return Ok(());
            }
            let staged_ch_id = staged_blob_16(r, 2)?;
            let resolved_ch_id = match ch_res
                .by_staged_id
                .get(&(staged_rid, staged_ch_id))
                .copied()
            {
                Some(id) => id,
                None => {
                    if ch_exists.query_row(params![&staged_ch_id[..], &resolved_rid[..]], |x| {
                        x.get::<_, bool>(0)
                    })? {
                        staged_ch_id
                    } else {
                        return Ok(());
                    }
                }
            };
            if occupied_slots.contains(&(resolved_rid, slot_index))
                || slotted_channels.contains(&(resolved_rid, resolved_ch_id))
            {
                return Ok(());
            }
            let updated_at_ms: i64 = r.get(3)?;
            ins.execute(params![
                &resolved_rid[..],
                i64::from(slot_index),
                &resolved_ch_id[..],
                updated_at_ms,
            ])?;
            occupied_slots.insert((resolved_rid, slot_index));
            slotted_channels.insert((resolved_rid, resolved_ch_id));
            ctx.result
                .channel_slots_affected_by_import
                .entry(resolved_rid)
                .or_default()
                .insert(slot_index);
            Ok(())
        },
    )
}

fn commit_media_blobs(tx: &Transaction<'_>, ctx: &mut CommitCtx<'_>) -> Result<(), BackupError> {
    ctx.check_cancel()?;
    tx.execute(
        "INSERT OR IGNORE INTO main.media_blobs (sha256, media_kind, byte_len, created_at_ms, data)
         SELECT sha256, media_kind, byte_len, created_at_ms, data
         FROM staging.media_blobs;",
        [],
    )?;
    Ok(())
}

struct SkippedIncomingPath {
    local_id: UuidBytes,
    created_at_ms: i64,
    path_nodes: Option<Vec<u8>>,
    path_length: i64,
    snr: Option<f64>,
    rssi: Option<i64>,
}

struct LiftedReactionCarrier {
    radio_id: UuidBytes,
    contact_id: Option<UuidBytes>,
    channel_id: Option<UuidBytes>,
    raw_target_message_id: UuidBytes,
    text: String,
    created_at_ms: i64,
    direction: i64,
    status: MessageStatus,
    failure_seen: bool,
    reaction_sender_name: Option<String>,
    sender_node_name: Option<String>,
}

#[derive(Default)]
struct CommitMessagesOutput {
    all_message_ids: HashSet<UuidBytes>,
    dropped_message_ids: HashSet<UuidBytes>,
    message_id_map: HashMap<UuidBytes, UuidBytes>,
    skipped_incoming_paths: Vec<SkippedIncomingPath>,
    lifted_reactions: Vec<LiftedReactionCarrier>,
    contact_max_dates: HashMap<UuidBytes, i64>,
    channel_max_dates: HashMap<UuidBytes, i64>,
    touched_contacts: BTreeSet<UuidBytes>,
    touched_channels: BTreeSet<UuidBytes>,
}

fn record_visible_message_sort_date(
    out: &mut CommitMessagesOutput,
    cid: Option<UuidBytes>,
    ch_id: Option<UuidBytes>,
    sort_date_ms: i64,
) {
    if let Some(c) = cid {
        bump_max_date(&mut out.contact_max_dates, c, sort_date_ms);
    }
    if let Some(ch_id) = ch_id {
        bump_max_date(&mut out.channel_max_dates, ch_id, sort_date_ms);
    }
}

fn load_channel_secrets(tx: &Transaction<'_>) -> Result<HashMap<UuidBytes, [u8; 16]>, BackupError> {
    let mut map = HashMap::new();
    for_each_row(
        tx,
        "SELECT id, canonical_secret FROM main.channels;",
        [],
        |r| {
            let id = main_blob_16(r, 0)?;
            let raw: Vec<u8> = r.get(1)?;
            if let Ok(secret) = <[u8; 16]>::try_from(raw) {
                map.insert(id, secret);
            }
            Ok(())
        },
    )?;
    Ok(map)
}

fn load_contact_key_prefixes(
    tx: &Transaction<'_>,
) -> Result<HashMap<UuidBytes, [u8; 6]>, BackupError> {
    let mut map = HashMap::new();
    for_each_row(tx, "SELECT id, public_key FROM main.contacts;", [], |r| {
        let id = main_blob_16(r, 0)?;
        let pk: Vec<u8> = r.get(1)?;
        if let Some(prefix) = pk.get(..6).and_then(|s| <[u8; 6]>::try_from(s).ok()) {
            map.insert(id, prefix);
        }
        Ok(())
    })?;
    Ok(map)
}

fn load_radio_node_names(tx: &Transaction<'_>) -> Result<HashMap<UuidBytes, String>, BackupError> {
    let mut map = HashMap::new();
    for_each_row(
        tx,
        "SELECT radio_id, node_name FROM main.radios;",
        [],
        |r| {
            map.insert(main_blob_16(r, 0)?, r.get(1)?);
            Ok(())
        },
    )?;
    Ok(map)
}

fn extract_datagram_payload(
    payload_kind: MessagePayloadKind,
    media_blob: Option<&[u8]>,
    text: &str,
    ts: u32,
    sts: Option<u32>,
    sender: Option<&str>,
) -> Option<(u16, Vec<u8>)> {
    match payload_kind {
        MessagePayloadKind::Text => None,
        MessagePayloadKind::McoImage => media_blob
            .map(|b| (MCO_IMAGE_APP_DATA_TYPE, b.to_vec()))
            .or_else(|| {
                classify_channel_datagram_for_transport(
                    MessageTransport::ChannelDataMcoImage,
                    text,
                    ts,
                    sts,
                    sender,
                )
            }),
        MessagePayloadKind::MeshSeq => media_blob
            .map(|b| (MESH_SEQ_APP_DATA_TYPE, b.to_vec()))
            .or_else(|| {
                classify_channel_datagram_for_transport(
                    MessageTransport::ChannelDataMeshSeq,
                    text,
                    ts,
                    sts,
                    sender,
                )
            }),
    }
}

#[allow(clippy::too_many_arguments)]
fn compute_canonical_message_dedup_key(
    dir: i64,
    payload_kind: MessagePayloadKind,
    ch_id: Option<UuidBytes>,
    cid: Option<UuidBytes>,
    sender_key_prefix: Option<&[u8]>,
    sender_node_name: Option<&str>,
    text_type: u8,
    ts: u32,
    sts: Option<u32>,
    text: &str,
    datagram: Option<(u16, &[u8])>,
    channel_secrets: &HashMap<UuidBytes, [u8; 16]>,
    contact_prefixes: &HashMap<UuidBytes, [u8; 6]>,
) -> Option<String> {
    if dir == MESSAGE_DIRECTION_OUTGOING && payload_kind == MessagePayloadKind::Text {
        return None;
    }
    let wire_sender_ts = sts.unwrap_or(ts);
    if let Some(c_id) = ch_id {
        let secret = channel_secrets.get(&c_id)?;
        return match payload_kind {
            MessagePayloadKind::Text => Some(channel_text_dedup_key(
                secret,
                wire_sender_ts,
                sender_node_name,
                text,
            )),
            MessagePayloadKind::McoImage | MessagePayloadKind::MeshSeq => {
                let (data_type, raw) = datagram?;
                Some(channel_datagram_dedup_key(secret, data_type, raw))
            }
        };
    }
    let prefix6 = sender_key_prefix
        .and_then(|p| <[u8; 6]>::try_from(p).ok())
        .or_else(|| cid.and_then(|c| contact_prefixes.get(&c).copied()))?;
    Some(direct_message_dedup_key(
        &prefix6,
        wire_sender_ts,
        text_type,
        text,
    ))
}

fn commit_messages(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    contact_id_map: &HashMap<UuidBytes, UuidBytes>,
    valid_contacts: &HashSet<UuidBytes>,
    ch_res: &StagedChannelResolution,
) -> Result<CommitMessagesOutput, BackupError> {
    let channel_secrets = load_channel_secrets(tx)?;
    let contact_prefixes = load_contact_key_prefixes(tx)?;
    let mut skipped_dg_by_key: HashMap<(UuidBytes, String), UuidBytes> = HashMap::new();
    let mut out = CommitMessagesOutput::default();
    for_each_row(tx, "SELECT id FROM main.messages;", [], |r| {
        out.all_message_ids.insert(main_blob_16(r, 0)?);
        Ok(())
    })?;
    let mut pending_ref_remaps: Vec<(UuidBytes, Option<UuidBytes>)> = Vec::new();
    let (mut stored_dg, mut accepted_dg) = (
        HashMap::<(UuidBytes, UuidBytes), DatagramBuckets>::new(),
        HashMap::<DatagramBucketKey, Vec<(u32, UuidBytes)>>::new(),
    );
    let (mut inserted, mut skipped, mut dropped) = (0usize, 0usize, 0usize);
    let mut seq = read_admitted_seq_high_water_tx(tx)?;

    let pre_existing_main_rows = table_row_count(tx, "SELECT COUNT(*) FROM main.messages;")?;
    let staged_rows = table_row_count(tx, "SELECT COUNT(*) FROM staging.messages;")?;
    let bulk_fts = should_bulk_rebuild_fts(staged_rows, pre_existing_main_rows);
    if bulk_fts {
        tx.execute_batch(
            "DROP TRIGGER IF EXISTS main.trg_messages_fts_ai;
             DROP TRIGGER IF EXISTS main.trg_messages_fts_ad;
             DROP TRIGGER IF EXISTS main.trg_messages_fts_au;",
        )?;
    }

    let mut msg_owner = tx.prepare("SELECT radio_id FROM main.messages WHERE id = ?1 LIMIT 1;")?;
    let mut msg_exists = tx.prepare("SELECT EXISTS(SELECT 1 FROM main.messages WHERE id = ?1);")?;
    let mut find_by_dk = tx.prepare(
        "SELECT id FROM main.messages WHERE radio_id = ?1 AND deduplication_key = ?2 LIMIT 1;",
    )?;
    let mut find_matching_outgoing = tx.prepare(
        "SELECT id FROM main.messages
         WHERE radio_id = ?1
           AND direction_raw_value = 1
           AND contact_id IS ?2
           AND channel_id IS ?3
           AND timestamp = ?4
           AND created_at_ms = ?5
           AND text = ?6
         LIMIT 1;",
    )?;
    let mut find_incoming_by_dk = tx.prepare(
        "SELECT MIN(id) FROM main.messages WHERE deduplication_key = ?1 AND radio_id = ?2 AND direction_raw_value != 1;",
    )?;
    let mut dk_exists_stmt = tx.prepare(
        "SELECT EXISTS(SELECT 1 FROM main.messages WHERE radio_id = ?1 AND deduplication_key = ?2);",
    )?;
    let mut media_data_stmt =
        tx.prepare("SELECT data FROM main.media_blobs WHERE sha256 = ?1 LIMIT 1;")?;
    let mut ins = tx.prepare(
        "INSERT INTO main.messages (
             admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms,
             sort_date_ms, direction_raw_value, status, text_type_raw_value, ack_code, path_length,
             snr, rssi, path_nodes, sender_key_prefix, sender_node_name, reply_to_id,
             round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts,
             deduplication_key, link_preview_url, link_preview_title, contains_self_mention,
             mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary,
             route_type_raw_value, region_scope, region_scope_matches_json, transport_raw_value,
             payload_kind, media_sha256, has_wire_send_time, has_inline_media,
             searchable_text_override, updated_at_ms
         )
         SELECT ?8, ?7, ?2, ?3, ?4, text, timestamp, created_at_ms,
                sort_date_ms, direction_raw_value, status, text_type_raw_value, ack_code, path_length,
                snr, rssi, path_nodes, sender_key_prefix, sender_node_name, ?5,
                round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts,
                ?6, link_preview_url, link_preview_title, contains_self_mention,
                mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary,
                route_type_raw_value, region_scope, region_scope_matches_json, transport_raw_value,
                payload_kind, media_sha256, has_wire_send_time, has_inline_media,
                searchable_text_override, updated_at_ms
         FROM staging.messages WHERE rowid = ?1;",
    )?;

    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, raw_radio_id, contact_id, channel_id, text, timestamp,
                created_at_ms, direction_raw_value, path_length, snr, rssi, path_nodes,
                sender_node_name, sender_timestamp, reaction_target_message_id,
                reaction_sender_name, reply_to_id, sort_date_ms, status, legacy_channel_index,
                text_type_raw_value, sender_key_prefix, failure_seen, payload_kind, media_sha256,
                has_wire_send_time, deduplication_key
         FROM staging.messages
         ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, id ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, id) = (r.get::<_, i64>(0)?, staged_blob_16(r, 1)?);
            let staged_rid = staged_blob_16(r, 2)?;
            let raw_rid = staged_blob_16(r, 3)?;
            let Some(rid) = ctx.resolve_radio(staged_rid) else {
                skipped += 1;
                return Ok(());
            };
            let mut cid = staged_opt_blob_16(r, 4)?;
            let staged_ch_id = staged_opt_blob_16(r, 5)?;
            let legacy_ch_idx = r.get::<_, Option<i64>>(21)?.map(|v| v as u8);
            let ch_id = if let Some(scid) = staged_ch_id {
                let Some(&mapped) = ch_res.by_staged_id.get(&(staged_rid, scid)) else {
                    out.dropped_message_ids.insert(id);
                    dropped += 1;
                    return Ok(());
                };
                Some(mapped)
            } else if let Some(cidx) = legacy_ch_idx {
                let Some(&mapped) = ch_res.by_legacy_slot.get(&(raw_rid, cidx)) else {
                    out.dropped_message_ids.insert(id);
                    dropped += 1;
                    return Ok(());
                };
                Some(mapped)
            } else {
                None
            };
            if ch_id.is_some() {
                cid = None;
            }
            let text: String = r.get(6)?;
            let (ts, created_at_ms, dir) = (
                clamp_u32(r.get(7)?),
                r.get::<_, i64>(8)?,
                r.get::<_, i64>(9)?,
            );
            let (path_len, snr, rssi, path_nodes): (
                i64,
                Option<f64>,
                Option<i64>,
                Option<Vec<u8>>,
            ) = (r.get(10)?, r.get(11)?, r.get(12)?, r.get(13)?);
            let sender: Option<String> = r.get(14)?;
            let sts = r.get::<_, Option<i64>>(15)?.map(clamp_u32);
            let (rx_target, rx_sender, reply_to): (
                Option<UuidBytes>,
                Option<String>,
                Option<UuidBytes>,
            ) = (
                staged_opt_blob_16(r, 16)?,
                r.get(17)?,
                staged_opt_blob_16(r, 18)?,
            );
            let (sort_date_ms, status_raw): (i64, String) = (r.get(19)?, r.get(20)?);
            let status = MessageStatus::from_sql(dir, ch_id.is_some(), &status_raw)
                .map_err(|_| BackupError::InvalidFile)?;
            let text_type = u8::try_from(r.get::<_, i64>(22)?).unwrap_or(0);
            let sender_key_prefix: Option<Vec<u8>> = r.get(23)?;
            let failure_seen: bool = r.get(24)?;
            let payload_kind_raw: String = r.get(25)?;
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)
                .map_err(|_| BackupError::InvalidFile)?;
            let media_sha256 = staged_opt_sha256(r, 26)?;
            let has_wire_send_time: bool = r.get(27)?;
            let staged_dk: Option<String> = r.get(28)?;

            remap_dm_contact(&mut cid, contact_id_map);
            if cid.is_some_and(|c| !valid_contacts.contains(&c)) {
                cid = None;
            }

            if is_legacy_reaction_carrier(rx_target.is_some(), &text, dir, status, ch_id.is_none())
            {
                if let Some(raw_target_message_id) = rx_target {
                    out.lifted_reactions.push(LiftedReactionCarrier {
                        radio_id: rid,
                        contact_id: cid,
                        channel_id: ch_id,
                        raw_target_message_id,
                        text,
                        created_at_ms,
                        direction: dir,
                        status,
                        failure_seen,
                        reaction_sender_name: rx_sender,
                        sender_node_name: sender,
                    });
                }
                skipped += 1;
                return Ok(());
            }

            if dir == MESSAGE_DIRECTION_OUTGOING && ch_id.is_none() && cid.is_none() {
                out.dropped_message_ids.insert(id);
                dropped += 1;
                return Ok(());
            }

            let media_blob: Option<Vec<u8>> = if let Some(sha) = media_sha256 {
                media_data_stmt
                    .query_row([&sha[..]], |mr| mr.get::<_, Vec<u8>>(0))
                    .optional()?
            } else {
                None
            };
            let effective_ts = if ts == 0 {
                ms_to_unix_secs_floor(created_at_ms)
            } else {
                ts
            };
            let dg = ch_id.and_then(|_| {
                extract_datagram_payload(
                    payload_kind,
                    media_blob.as_deref(),
                    &text,
                    effective_ts,
                    sts,
                    sender.as_deref(),
                )
            });
            let canonical_dk = compute_canonical_message_dedup_key(
                dir,
                payload_kind,
                ch_id,
                cid,
                sender_key_prefix.as_deref(),
                sender.as_deref(),
                text_type,
                effective_ts,
                sts,
                &text,
                dg.as_ref().map(|(dt, b)| (*dt, b.as_slice())),
                &channel_secrets,
                &contact_prefixes,
            );
            let incoming_base_dk = if dir == MESSAGE_DIRECTION_INCOMING {
                Some(canonical_dk.clone().unwrap_or_else(|| {
                    staged_dk
                        .as_deref()
                        .filter(|k| !k.is_empty())
                        .map(str::to_owned)
                        .unwrap_or_else(|| {
                            fallback_incoming_message_dedup_key(
                                rid,
                                cid,
                                ch_id,
                                sts.unwrap_or(effective_ts),
                                text_type,
                                sender_key_prefix.as_deref(),
                                sender.as_deref(),
                                &text,
                                media_blob.as_deref(),
                            )
                        })
                }))
            } else {
                None
            };
            let is_clockless = payload_kind != MessagePayloadKind::Text && !has_wire_send_time;

            let (target_id, effective_dk) = if dir == MESSAGE_DIRECTION_OUTGOING {
                if let Some(owner) = msg_owner
                    .query_row([&id[..]], |x| crate::db::blob_uuid(x, 0))
                    .optional()?
                    && owner == rid
                {
                    out.all_message_ids.insert(id);
                    skipped += 1;
                    return Ok(());
                }
                if let Some(ref sdk) = staged_dk
                    && !sdk.is_empty()
                    && let Some(existing_id) = find_by_dk
                        .query_row(params![&rid[..], sdk.as_str()], |x| {
                            crate::db::blob_uuid(x, 0)
                        })
                        .optional()?
                {
                    if existing_id != id {
                        out.message_id_map.insert(id, existing_id);
                    }
                    out.all_message_ids.insert(existing_id);
                    skipped += 1;
                    return Ok(());
                }
                if let Some(existing_id) = find_matching_outgoing
                    .query_row(
                        params![
                            &rid[..],
                            cid.as_ref().map(|b| &b[..]),
                            ch_id.as_ref().map(|b| &b[..]),
                            i64::from(ts),
                            created_at_ms,
                            &text,
                        ],
                        |x| crate::db::blob_uuid(x, 0),
                    )
                    .optional()?
                {
                    if existing_id != id {
                        out.message_id_map.insert(id, existing_id);
                    }
                    out.all_message_ids.insert(existing_id);
                    skipped += 1;
                    return Ok(());
                }

                let conv_id = cid.or(ch_id).unwrap_or(rid);
                let base_dk = staged_dk
                    .filter(|k| !k.is_empty())
                    .or(canonical_dk)
                    .unwrap_or_else(|| outgoing_message_dedup_key(&conv_id, created_at_ms, &id));
                let mut eff_dk = base_dk.clone();
                let mut disambig = 1u64;
                while dk_exists_stmt
                    .query_row(params![&rid[..], eff_dk.as_str()], |x| x.get::<_, bool>(0))?
                {
                    eff_dk = format!("{base_dk}:{disambig}");
                    disambig = disambig.wrapping_add(1);
                }
                let candidate = if rid == staged_rid
                    && !msg_exists.query_row([&id[..]], |x| x.get::<_, bool>(0))?
                {
                    id
                } else {
                    let derived = derive_message_id(&rid, &eff_dk);
                    disambiguate_id(&mut msg_exists, &crate::codec::uuid_v5::NS_MESSAGE, derived)?
                };
                if candidate != id {
                    out.message_id_map.insert(id, candidate);
                }
                (candidate, eff_dk)
            } else {
                let mut skip_incoming = |win: UuidBytes| {
                    if win != id {
                        out.message_id_map.insert(id, win);
                    }
                    out.all_message_ids.insert(win);
                    out.skipped_incoming_paths.push(SkippedIncomingPath {
                        local_id: win,
                        created_at_ms,
                        path_nodes: path_nodes.clone(),
                        path_length: path_len,
                        snr,
                        rssi,
                    });
                    skipped += 1;
                };
                if !is_clockless && let Some(ref dk_str) = incoming_base_dk {
                    let in_key = (rid, dk_str.clone());
                    let db_match = find_incoming_by_dk
                        .query_row(params![dk_str.as_str(), &rid[..]], |x| {
                            crate::db::opt_blob_uuid(x, 0)
                        })?;
                    let mem_match = skipped_dg_by_key.get(&in_key).copied();
                    let existing = [db_match, mem_match].into_iter().flatten().min();
                    if let Some(win) = existing {
                        skip_incoming(win);
                        return Ok(());
                    }
                }
                if let (Some(c_id), Some((dt, blob))) = (ch_id, dg.clone()) {
                    let bkey = (rid, c_id, dt, blob);
                    if let Entry::Vacant(e) = stored_dg.entry((rid, c_id)) {
                        e.insert(load_stored_datagrams(tx, &rid, c_id)?);
                    }
                    let win = datagram_match_window(effective_ts);
                    let in_win = |v: &Vec<(u32, UuidBytes)>| {
                        v.iter()
                            .find(|(cts, _)| win.contains(cts))
                            .map(|(_, mid)| *mid)
                    };
                    if let Some(match_id) = stored_dg
                        .get(&(rid, c_id))
                        .and_then(|m| m.get(&bkey))
                        .and_then(in_win)
                        .or_else(|| accepted_dg.get(&bkey).and_then(in_win))
                    {
                        skip_incoming(match_id);
                        if let Some(ref dk_str) = incoming_base_dk {
                            skipped_dg_by_key
                                .entry((rid, dk_str.clone()))
                                .and_modify(|cur| *cur = (*cur).min(match_id))
                                .or_insert(match_id);
                        }
                        return Ok(());
                    }
                }
                if !is_clockless
                    && let Some(owner) = msg_owner
                        .query_row([&id[..]], |x| crate::db::blob_uuid(x, 0))
                        .optional()?
                    && owner == rid
                {
                    out.all_message_ids.insert(id);
                    skipped += 1;
                    return Ok(());
                }

                let base = incoming_base_dk.expect("incoming dedup key");
                let mut eff_dk = base.clone();
                if dk_exists_stmt
                    .query_row(params![&rid[..], eff_dk.as_str()], |x| x.get::<_, bool>(0))?
                {
                    eff_dk = format!("{base}#ts:{effective_ts}");
                    let mut disambig = 1u64;
                    while dk_exists_stmt
                        .query_row(params![&rid[..], eff_dk.as_str()], |x| x.get::<_, bool>(0))?
                    {
                        eff_dk = format!("{base}#ts:{effective_ts}:{disambig}");
                        disambig = disambig.wrapping_add(1);
                    }
                }
                let candidate = if rid == staged_rid
                    && eff_dk == base
                    && !msg_exists.query_row([&id[..]], |x| x.get::<_, bool>(0))?
                {
                    id
                } else {
                    let derived = derive_message_id(&rid, &eff_dk);
                    disambiguate_id(&mut msg_exists, &crate::codec::uuid_v5::NS_MESSAGE, derived)?
                };
                if candidate != id {
                    out.message_id_map.insert(id, candidate);
                }
                (candidate, eff_dk)
            };

            seq += 1;
            let admitted_seq = seq;
            out.all_message_ids.insert(target_id);
            ins.execute(params![
                rowid,
                &rid[..],
                cid.as_ref().map(|b| &b[..]),
                ch_id.as_ref().map(|b| &b[..]),
                reply_to.as_ref().map(|b| &b[..]),
                effective_dk.as_str(),
                &target_id[..],
                admitted_seq,
            ])?;
            if let Some(c_id) = ch_id {
                out.touched_channels.insert(c_id);
            } else if let Some(contact_id) = cid {
                out.touched_contacts.insert(contact_id);
            }
            inserted += 1;
            record_visible_message_sort_date(&mut out, cid, ch_id, sort_date_ms);
            if reply_to.is_some() {
                pending_ref_remaps.push((target_id, reply_to));
            }
            if dir == MESSAGE_DIRECTION_INCOMING
                && let (Some(c_id), Some((dt, blob))) = (ch_id, dg)
            {
                accepted_dg
                    .entry((rid, c_id, dt, blob))
                    .or_default()
                    .push((effective_ts, target_id));
            }
            Ok(())
        },
    )?;

    if inserted > 0 {
        bump_admitted_seq_high_water_tx(tx, seq)?;
    }

    if !pending_ref_remaps.is_empty() && !out.message_id_map.is_empty() {
        let mut upd_refs =
            tx.prepare("UPDATE main.messages SET reply_to_id = ?2 WHERE id = ?1;")?;
        for (id, reply_to) in pending_ref_remaps {
            let new_reply = reply_to.map(|x| remap_id(&out.message_id_map, x));
            if new_reply != reply_to {
                upd_refs.execute(params![&id[..], new_reply.as_ref().map(|b| &b[..])])?;
            }
        }
    }

    if bulk_fts {
        tx.execute_batch(MESSAGES_FTS_TRIGGERS_DDL)?;
        if inserted > 0 {
            tx.execute_batch("INSERT INTO main.messages_fts(messages_fts) VALUES ('rebuild');")?;
        }
    }

    ctx.result
        .record(BackupModelKind::Messages, inserted, 0, skipped, dropped);
    Ok(out)
}

enum ReactionUpsertOutcome {
    Inserted,
    Promoted { status_changed: bool },
    Skipped,
}

#[allow(clippy::too_many_arguments)]
fn upsert_reaction_monotonic(
    tx: &Transaction<'_>,
    rx_exists: &mut rusqlite::Statement<'_>,
    staged_id: Option<UuidBytes>,
    same_parent_id: bool,
    mid: UuidBytes,
    rid: UuidBytes,
    cid: Option<UuidBytes>,
    emoji: &str,
    sender: &str,
    mhash: &str,
    raw_text: &str,
    received_at_ms: i64,
    incoming_status: ReactionStatus,
    incoming_failure_seen: bool,
    updated_at_ms: i64,
) -> Result<ReactionUpsertOutcome, BackupError> {
    let has_unattempted_pending = |reaction_id: UuidBytes| -> Result<bool, BackupError> {
        Ok(tx.query_row(
            "SELECT EXISTS(
                 SELECT 1 FROM main.local_pending_sends
                 WHERE kind = 'reaction_send'
                   AND reaction_id = ?1
                   AND attempt_count = 0
                   AND ack_deadline_ms IS NULL
             );",
            [&reaction_id[..]],
            |r| r.get::<_, bool>(0),
        )?)
    };

    let promote_existing = |existing_id: UuidBytes,
                            existing_status: ReactionStatus,
                            existing_failure_seen: bool,
                            candidate_status: ReactionStatus,
                            candidate_failure_seen: bool|
     -> Result<ReactionUpsertOutcome, BackupError> {
        let coerced_status = if candidate_status == ReactionStatus::OutgoingPending
            && !has_unattempted_pending(existing_id)?
        {
            ReactionStatus::OutgoingFailed
        } else {
            candidate_status
        };
        if coerced_status.delivery_rank() > existing_status.delivery_rank() {
            let next_failure_seen = if coerced_status == ReactionStatus::OutgoingFailed {
                existing_failure_seen || candidate_failure_seen
            } else {
                false
            };
            tx.execute(
                "UPDATE main.reactions
                 SET status_raw_value = ?2, failure_seen = ?3, updated_at_ms = MAX(updated_at_ms, ?4)
                 WHERE id = ?1;",
                params![
                    &existing_id[..],
                    coerced_status.as_i64(),
                    next_failure_seen,
                    updated_at_ms,
                ],
            )?;
            Ok(ReactionUpsertOutcome::Promoted {
                status_changed: true,
            })
        } else if coerced_status == ReactionStatus::OutgoingFailed
            && existing_status == ReactionStatus::OutgoingFailed
            && !existing_failure_seen
            && candidate_failure_seen
        {
            tx.execute(
                "UPDATE main.reactions SET failure_seen = 1 WHERE id = ?1;",
                [&existing_id[..]],
            )?;
            Ok(ReactionUpsertOutcome::Promoted {
                status_changed: false,
            })
        } else {
            Ok(ReactionUpsertOutcome::Skipped)
        }
    };

    let conflict: Option<(UuidBytes, i64, bool)> = tx
        .query_row(
            "SELECT id, status_raw_value, failure_seen
             FROM main.reactions
             WHERE message_id = ?1 AND sender_name = ?2 AND emoji = ?3
             LIMIT 1;",
            params![&mid[..], sender, emoji],
            |r| Ok((crate::db::blob_uuid(r, 0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    if let Some((existing_id, existing_raw, existing_failure_seen)) = conflict {
        let existing_status = ReactionStatus::from_sql_i64(existing_raw)?;
        return promote_existing(
            existing_id,
            existing_status,
            existing_failure_seen,
            incoming_status,
            incoming_failure_seen,
        );
    }

    let target_id = if let Some(sid) = staged_id
        && same_parent_id
        && !rx_exists.query_row([&sid[..]], |r| r.get::<_, bool>(0))?
    {
        sid
    } else {
        let derived = derive_reaction_id(&mid, sender, emoji);
        disambiguate_id(rx_exists, &crate::codec::uuid_v5::NS_REACTION, derived)?
    };
    let (final_status, final_failure_seen) = if incoming_status == ReactionStatus::OutgoingPending {
        (ReactionStatus::OutgoingFailed, false)
    } else {
        (
            incoming_status,
            incoming_status == ReactionStatus::OutgoingFailed && incoming_failure_seen,
        )
    };
    tx.execute(
        &format!(
            "INSERT INTO main.reactions ({REACTION_SELECT_COLS})
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12);"
        ),
        params![
            &target_id[..],
            &mid[..],
            emoji,
            sender,
            mhash,
            raw_text,
            received_at_ms,
            cid.as_ref().map(|b| &b[..]),
            &rid[..],
            final_status.as_i64(),
            final_failure_seen,
            updated_at_ms,
        ],
    )?;
    Ok(ReactionUpsertOutcome::Inserted)
}

fn commit_reactions_and_recompute(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    contact_id_map: &HashMap<UuidBytes, UuidBytes>,
    valid_contacts: &HashSet<UuidBytes>,
    ch_res: &StagedChannelResolution,
    msg_out: &CommitMessagesOutput,
    affected_messages: &mut HashSet<UuidBytes>,
) -> Result<(), BackupError> {
    let (mut rx_ins, mut rx_merged, mut rx_skip, mut rx_drop) = (0usize, 0usize, 0usize, 0usize);
    let mut rx_exists = tx.prepare("SELECT EXISTS(SELECT 1 FROM main.reactions WHERE id = ?1);")?;
    let radio_names = load_radio_node_names(tx)?;

    let sel_rx_sql = format!(
        "SELECT {REACTION_SELECT_COLS}, legacy_channel_index FROM staging.reactions ORDER BY rowid ASC;"
    );
    for_each_row(tx, &sel_rx_sql, [], |r| {
        ctx.check_cancel()?;
        let staged_rx_id = staged_blob_16(r, 0)?;
        let raw_rid = staged_blob_16(r, 8)?;
        let Some(rid) = ctx.resolve_radio(raw_rid) else {
            rx_skip += 1;
            return Ok(());
        };
        let raw_mid = staged_blob_16(r, 1)?;
        if msg_out.dropped_message_ids.contains(&raw_mid) {
            rx_drop += 1;
            return Ok(());
        }
        if let Some(cidx) = r.get::<_, Option<i64>>(12)?.map(|v| v as u8)
            && !ch_res.by_legacy_slot.contains_key(&(raw_rid, cidx))
        {
            rx_drop += 1;
            return Ok(());
        }
        let mid = remap_id(&msg_out.message_id_map, raw_mid);
        if !msg_out.all_message_ids.contains(&mid) {
            rx_skip += 1;
            return Ok(());
        }
        let (emoji, sender, mhash, raw_text): (String, String, String, String) =
            (r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?);
        let received_at_ms: i64 = r.get(6)?;
        let mut cid = staged_opt_blob_16(r, 7)?;
        let status = ReactionStatus::from_sql_i64(r.get(9)?)?;
        let failure_seen: bool = r.get(10)?;
        let updated_at_ms: i64 = r.get(11)?;
        remap_dm_contact(&mut cid, contact_id_map);
        if cid.is_some_and(|c| !valid_contacts.contains(&c)) {
            cid = None;
        }
        match upsert_reaction_monotonic(
            tx,
            &mut rx_exists,
            Some(staged_rx_id),
            mid == raw_mid,
            mid,
            rid,
            cid,
            &emoji,
            &sender,
            &mhash,
            &raw_text,
            received_at_ms,
            status,
            failure_seen,
            updated_at_ms,
        )? {
            ReactionUpsertOutcome::Inserted => {
                affected_messages.insert(mid);
                rx_ins += 1;
            }
            ReactionUpsertOutcome::Promoted { status_changed } => {
                if status_changed {
                    affected_messages.insert(mid);
                }
                rx_merged += 1;
            }
            ReactionUpsertOutcome::Skipped => rx_skip += 1,
        }
        Ok(())
    })?;

    for carrier in &msg_out.lifted_reactions {
        ctx.check_cancel()?;
        if msg_out
            .dropped_message_ids
            .contains(&carrier.raw_target_message_id)
        {
            rx_drop += 1;
            continue;
        }
        let mid = remap_id(&msg_out.message_id_map, carrier.raw_target_message_id);
        let target_exists = msg_out.all_message_ids.contains(&mid)
            || tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM main.messages WHERE id = ?1 AND radio_id = ?2);",
                params![&mid[..], &carrier.radio_id[..]],
                |r| r.get::<_, bool>(0),
            )?;
        if !target_exists {
            rx_skip += 1;
            continue;
        }
        let Some((emoji, mhash)) =
            parse_legacy_reaction_carrier_text(&carrier.text, carrier.channel_id.is_none())
        else {
            rx_skip += 1;
            continue;
        };
        let sender = carrier
            .reaction_sender_name
            .as_deref()
            .filter(|s| !s.is_empty())
            .or_else(|| {
                carrier
                    .sender_node_name
                    .as_deref()
                    .filter(|s| !s.is_empty())
            })
            .or_else(|| {
                radio_names
                    .get(&carrier.radio_id)
                    .map(String::as_str)
                    .filter(|s| !s.is_empty())
            })
            .unwrap_or("");
        let (status, failure_seen) =
            map_legacy_carrier_status(carrier.direction, carrier.status, carrier.failure_seen);
        match upsert_reaction_monotonic(
            tx,
            &mut rx_exists,
            None,
            false,
            mid,
            carrier.radio_id,
            carrier.contact_id,
            &emoji,
            sender,
            &mhash,
            &carrier.text,
            carrier.created_at_ms,
            status,
            failure_seen,
            0,
        )? {
            ReactionUpsertOutcome::Inserted => {
                affected_messages.insert(mid);
                rx_ins += 1;
            }
            ReactionUpsertOutcome::Promoted { status_changed } => {
                if status_changed {
                    affected_messages.insert(mid);
                }
                rx_merged += 1;
            }
            ReactionUpsertOutcome::Skipped => rx_skip += 1,
        }
    }

    ctx.result.record(
        BackupModelKind::Reactions,
        rx_ins,
        rx_merged,
        rx_skip,
        rx_drop,
    );
    recompute_message_caches(tx, affected_messages, ctx.cancel)
}

fn recompute_message_caches(
    tx: &Transaction<'_>,
    affected: &HashSet<UuidBytes>,
    cancel: &AtomicBool,
) -> Result<(), BackupError> {
    if affected.is_empty() {
        return Ok(());
    }
    let mut q_rep =
        tx.prepare("SELECT COUNT(*) FROM main.message_repeats WHERE message_id = ?1;")?;
    let mut q_rx = tx.prepare(
        "SELECT emoji, COUNT(*) AS cnt
         FROM main.reactions
         WHERE message_id = ?1 AND status_raw_value IN (0, 2, 3)
         GROUP BY emoji
         ORDER BY cnt DESC, MIN(received_at_ms) ASC, emoji ASC;",
    )?;
    let mut upd = tx.prepare(
        "UPDATE main.messages SET heard_repeats = ?2, reaction_summary = ?3 WHERE id = ?1;",
    )?;
    for mid in affected {
        check_cancel(cancel)?;
        let rep_count: i64 = q_rep.query_row([&mid[..]], |r| r.get(0))?;
        let mut entries: Vec<ReactionSummaryEntry> = Vec::new();
        let mut rows = q_rx.query([&mid[..]])?;
        while let Some(r) = rows.next()? {
            let count = u32::try_from(r.get::<_, i64>(1)?).unwrap_or(u32::MAX);
            entries.push(ReactionSummaryEntry {
                emoji: r.get(0)?,
                count,
            });
        }
        drop(rows);
        upd.execute(params![
            &mid[..],
            rep_count,
            format_reaction_summary_entries(&entries)
        ])?;
    }
    Ok(())
}

fn recompute_contact_stats_after_commit(
    tx: &Transaction<'_>,
    contact_id: &UuidBytes,
    existing_last_msg_ms: Option<i64>,
    is_repeater_or_blocked: bool,
    wm_sort: Option<i64>,
    wm_id: Option<UuidBytes>,
) -> Result<(), BackupError> {
    let has_msgs: bool = tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM main.messages WHERE contact_id = ?1 AND channel_id IS NULL);",
        [&contact_id[..]],
        |r| r.get(0),
    )?;
    if !has_msgs {
        if is_repeater_or_blocked {
            tx.execute(
                "UPDATE main.contacts SET unread_count = 0, unread_mention_count = 0 WHERE id = ?1;",
                [&contact_id[..]],
            )?;
        }
        return Ok(());
    }
    let mut computed_last_msg_ms: Option<i64> = None;
    {
        let mut stmt = tx.prepare(
            "SELECT sort_date_ms, payload_kind, text
             FROM main.messages
             WHERE contact_id = ?1 AND channel_id IS NULL
             ORDER BY sort_date_ms DESC, id DESC;",
        )?;
        let mut rows = stmt.query([&contact_id[..]])?;
        while let Some(r) = rows.next()? {
            let sort_ms: i64 = r.get(0)?;
            let kind: String = r.get(1)?;
            let text: String = r.get(2)?;
            if kind == "text" && mc1_codecs::reactions::is_reaction_text(&text, true) {
                continue;
            }
            computed_last_msg_ms = Some(sort_ms);
            break;
        }
    }
    let merged_last_msg_ms = match (existing_last_msg_ms, computed_last_msg_ms) {
        (Some(a), Some(b)) => Some(a.max(b)),
        (a, b) => a.or(b),
    };
    let mut unread_count = 0i64;
    let mut unread_mention_count = 0i64;
    if !is_repeater_or_blocked {
        let mut tally = |rows: &mut rusqlite::Rows<'_>| -> Result<(), BackupError> {
            while let Some(r) = rows.next()? {
                let kind: String = r.get(0)?;
                let text: String = r.get(1)?;
                let self_mention: i64 = r.get(2)?;
                let mention_seen: i64 = r.get(3)?;
                if !(kind == "text" && mc1_codecs::reactions::is_reaction_text(&text, true)) {
                    unread_count += 1;
                }
                if self_mention != 0 && mention_seen == 0 {
                    unread_mention_count += 1;
                }
            }
            Ok(())
        };
        match (wm_sort, wm_id) {
            (Some(ws), Some(wid)) => {
                let mut stmt = tx.prepare(
                    "SELECT payload_kind, text, contains_self_mention, mention_seen
                     FROM main.messages
                     WHERE contact_id = ?1 AND channel_id IS NULL AND direction_raw_value = 0
                       AND (sort_date_ms > ?2 OR (sort_date_ms = ?2 AND id > ?3));",
                )?;
                let mut rows = stmt.query(params![&contact_id[..], ws, &wid[..]])?;
                tally(&mut rows)?;
            }
            (Some(ws), None) => {
                let mut stmt = tx.prepare(
                    "SELECT payload_kind, text, contains_self_mention, mention_seen
                     FROM main.messages
                     WHERE contact_id = ?1 AND channel_id IS NULL AND direction_raw_value = 0
                       AND sort_date_ms > ?2;",
                )?;
                let mut rows = stmt.query(params![&contact_id[..], ws])?;
                tally(&mut rows)?;
            }
            (None, _) => {
                let mut stmt = tx.prepare(
                    "SELECT payload_kind, text, contains_self_mention, mention_seen
                     FROM main.messages
                     WHERE contact_id = ?1 AND channel_id IS NULL AND direction_raw_value = 0;",
                )?;
                let mut rows = stmt.query([&contact_id[..]])?;
                tally(&mut rows)?;
            }
        }
    }
    tx.execute(
        "UPDATE main.contacts
         SET last_message_date_ms = ?2, unread_count = ?3, unread_mention_count = ?4
         WHERE id = ?1;",
        params![
            &contact_id[..],
            merged_last_msg_ms,
            unread_count,
            unread_mention_count,
        ],
    )?;
    Ok(())
}

fn recompute_channel_stats_after_commit(
    tx: &Transaction<'_>,
    channel_id: &UuidBytes,
    existing_last_msg_ms: Option<i64>,
    wm_sort: Option<i64>,
    wm_id: Option<UuidBytes>,
) -> Result<(), BackupError> {
    let has_msgs: bool = tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM main.messages WHERE channel_id = ?1);",
        [&channel_id[..]],
        |r| r.get(0),
    )?;
    if !has_msgs {
        return Ok(());
    }
    let mut computed_last_msg_ms: Option<i64> = None;
    {
        let mut stmt = tx.prepare(
            "SELECT sort_date_ms, direction_raw_value, payload_kind, text
             FROM main.messages
             WHERE channel_id = ?1
             ORDER BY sort_date_ms DESC, id DESC;",
        )?;
        let mut rows = stmt.query([&channel_id[..]])?;
        while let Some(r) = rows.next()? {
            let sort_ms: i64 = r.get(0)?;
            let dir: i64 = r.get(1)?;
            let kind: String = r.get(2)?;
            let text: String = r.get(3)?;
            if dir == 1 && kind == "text" && mc1_codecs::reactions::is_reaction_text(&text, false) {
                continue;
            }
            computed_last_msg_ms = Some(sort_ms);
            break;
        }
    }
    let merged_last_msg_ms = match (existing_last_msg_ms, computed_last_msg_ms) {
        (Some(a), Some(b)) => Some(a.max(b)),
        (a, b) => a.or(b),
    };
    let mut unread_count = 0i64;
    let mut unread_mention_count = 0i64;
    let mut tally = |rows: &mut rusqlite::Rows<'_>| -> Result<(), BackupError> {
        while let Some(r) = rows.next()? {
            let kind: String = r.get(0)?;
            let text: String = r.get(1)?;
            let self_mention: i64 = r.get(2)?;
            let mention_seen: i64 = r.get(3)?;
            if !(kind == "text" && mc1_codecs::reactions::is_reaction_text(&text, false)) {
                unread_count += 1;
            }
            if self_mention != 0 && mention_seen == 0 {
                unread_mention_count += 1;
            }
        }
        Ok(())
    };
    match (wm_sort, wm_id) {
        (Some(ws), Some(wid)) => {
            let mut stmt = tx.prepare(
                "SELECT payload_kind, text, contains_self_mention, mention_seen
                 FROM main.messages
                 WHERE channel_id = ?1 AND direction_raw_value = 0
                   AND (sort_date_ms > ?2 OR (sort_date_ms = ?2 AND id > ?3));",
            )?;
            let mut rows = stmt.query(params![&channel_id[..], ws, &wid[..]])?;
            tally(&mut rows)?;
        }
        (Some(ws), None) => {
            let mut stmt = tx.prepare(
                "SELECT payload_kind, text, contains_self_mention, mention_seen
                 FROM main.messages
                 WHERE channel_id = ?1 AND direction_raw_value = 0
                   AND sort_date_ms > ?2;",
            )?;
            let mut rows = stmt.query(params![&channel_id[..], ws])?;
            tally(&mut rows)?;
        }
        (None, _) => {
            let mut stmt = tx.prepare(
                "SELECT payload_kind, text, contains_self_mention, mention_seen
                 FROM main.messages
                 WHERE channel_id = ?1 AND direction_raw_value = 0;",
            )?;
            let mut rows = stmt.query([&channel_id[..]])?;
            tally(&mut rows)?;
        }
    }
    tx.execute(
        "UPDATE main.channels
         SET last_message_date_ms = ?2, unread_count = ?3, unread_mention_count = ?4
         WHERE id = ?1;",
        params![
            &channel_id[..],
            merged_last_msg_ms,
            unread_count,
            unread_mention_count,
        ],
    )?;
    Ok(())
}

fn recompute_room_stats_after_commit(
    tx: &Transaction<'_>,
    room_membership_id: &UuidBytes,
    existing_last_msg_ms: Option<i64>,
    wm_sort: Option<i64>,
    wm_id: Option<UuidBytes>,
) -> Result<(), BackupError> {
    let has_msgs: bool = tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM main.room_messages WHERE room_membership_id = ?1);",
        [&room_membership_id[..]],
        |r| r.get(0),
    )?;
    if !has_msgs {
        return Ok(());
    }
    let unread_count: i64 = tx.query_row(
        "SELECT COUNT(*) FROM (
             SELECT
                 (CASE
                     WHEN timestamp > 0 AND created_at_ms >= timestamp * 1000 AND created_at_ms < (timestamp + 1) * 1000
                         THEN created_at_ms
                     WHEN timestamp > 0
                         THEN timestamp * 1000
                     ELSE created_at_ms
                 END) AS sort_ms,
                 id
             FROM main.room_messages
             WHERE room_membership_id = ?1 AND author_kind = 'remote'
         )
         WHERE ?2 IS NULL
            OR sort_ms > ?2
            OR (sort_ms = ?2 AND ?3 IS NOT NULL AND id > ?3);",
        params![
            &room_membership_id[..],
            wm_sort,
            wm_id.as_ref().map(|b| &b[..]),
        ],
        |r| r.get(0),
    )?;
    let newest_created_ms: Option<i64> = tx.query_row(
        "SELECT MAX(created_at_ms) FROM main.room_messages WHERE room_membership_id = ?1;",
        [&room_membership_id[..]],
        |r| r.get(0),
    )?;
    let merged_last_msg_ms = match (existing_last_msg_ms, newest_created_ms) {
        (Some(a), Some(b)) => Some(a.max(b)),
        (a, b) => a.or(b),
    };
    tx.execute(
        "UPDATE main.room_memberships
         SET unread_count = ?2, last_message_date_ms = ?3
         WHERE id = ?1;",
        params![&room_membership_id[..], unread_count, merged_last_msg_ms],
    )?;
    Ok(())
}

fn reconcile_conversation_read_states_and_stats(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    contacts: &CommittedContacts,
    ch_res: &StagedChannelResolution,
    room_memberships: &CommittedRoomMemberships,
    msg_out: &CommitMessagesOutput,
    rm_out: &CommitRoomMessagesOutput,
) -> Result<(), BackupError> {
    let mut contact_msg_exists = tx.prepare(
        "SELECT EXISTS(SELECT 1 FROM main.messages WHERE id = ?1 AND contact_id = ?2 AND channel_id IS NULL);",
    )?;
    let mut channel_msg_exists = tx
        .prepare("SELECT EXISTS(SELECT 1 FROM main.messages WHERE id = ?1 AND channel_id = ?2);")?;
    let mut room_msg_exists = tx.prepare(
        "SELECT EXISTS(SELECT 1 FROM main.room_messages WHERE id = ?1 AND room_membership_id = ?2);",
    )?;

    let mut all_contacts = contacts.touched_ids.clone();
    all_contacts.extend(msg_out.touched_contacts.iter().copied());
    for cid in all_contacts {
        ctx.check_cancel()?;
        let Some((local_sort, local_mid, local_rem, type_raw, is_blocked, mut last_msg_ms)) = tx
            .query_row(
                "SELECT last_read_sort_date_ms, last_read_message_id, has_unread_reminder,
                        type_raw_value, is_blocked, last_message_date_ms
                 FROM main.contacts WHERE id = ?1 LIMIT 1;",
                [&cid[..]],
                |r| {
                    Ok((
                        r.get::<_, Option<i64>>(0)?,
                        crate::db::opt_blob_uuid(r, 1)?,
                        r.get::<_, i64>(2)? != 0,
                        r.get::<_, i64>(3)?,
                        r.get::<_, i64>(4)? != 0,
                        r.get::<_, Option<i64>>(5)?,
                    ))
                },
            )
            .optional()?
        else {
            continue;
        };
        if let Some(&dt) = msg_out.contact_max_dates.get(&cid) {
            last_msg_ms = Some(last_msg_ms.map_or(dt, |cur| cur.max(dt)));
        }
        let valid_local_mid = match local_mid {
            Some(mid)
                if contact_msg_exists
                    .query_row(params![&mid[..], &cid[..]], |x| x.get::<_, bool>(0))? =>
            {
                Some(mid)
            }
            _ => None,
        };
        let (merged_sort, merged_mid, merged_rem) =
            if let Some(staged) = contacts.staged_read_state.get(&cid) {
                let remapped_mid = staged
                    .last_read_message_id
                    .map(|m| remap_id(&msg_out.message_id_map, m));
                let valid_staged_mid = match remapped_mid {
                    Some(mid)
                        if contact_msg_exists
                            .query_row(params![&mid[..], &cid[..]], |x| x.get::<_, bool>(0))? =>
                    {
                        Some(mid)
                    }
                    _ => None,
                };
                let (ms, mm) = merge_read_watermark(
                    (local_sort, valid_local_mid),
                    (staged.last_read_sort_date_ms, valid_staged_mid),
                );
                let mr = match (local_sort, staged.last_read_sort_date_ms) {
                    (Some(a), Some(b)) if b > a => staged.has_unread_reminder,
                    (Some(a), Some(b)) if a > b => local_rem,
                    (None, Some(_)) => staged.has_unread_reminder,
                    (Some(_), None) => local_rem,
                    _ => local_rem || staged.has_unread_reminder,
                };
                (ms, mm, mr)
            } else {
                (local_sort, valid_local_mid, local_rem)
            };
        tx.execute(
            "UPDATE main.contacts
             SET last_read_sort_date_ms = ?2,
                 last_read_message_id = ?3,
                 has_unread_reminder = ?4,
                 last_message_date_ms = ?5
             WHERE id = ?1;",
            params![
                &cid[..],
                merged_sort,
                merged_mid.as_ref().map(|b| &b[..]),
                i64::from(merged_rem),
                last_msg_ms,
            ],
        )?;
        recompute_contact_stats_after_commit(
            tx,
            &cid,
            last_msg_ms,
            type_raw == 2 || is_blocked,
            merged_sort,
            merged_mid,
        )?;
    }

    let mut all_channels = ch_res.touched_ids.clone();
    all_channels.extend(msg_out.touched_channels.iter().copied());
    for ch_id in all_channels {
        ctx.check_cancel()?;
        let Some((local_sort, local_mid, local_rem, mut last_msg_ms)) = tx
            .query_row(
                "SELECT last_read_sort_date_ms, last_read_message_id, has_unread_reminder,
                        last_message_date_ms
                 FROM main.channels WHERE id = ?1 LIMIT 1;",
                [&ch_id[..]],
                |r| {
                    Ok((
                        r.get::<_, Option<i64>>(0)?,
                        crate::db::opt_blob_uuid(r, 1)?,
                        r.get::<_, i64>(2)? != 0,
                        r.get::<_, Option<i64>>(3)?,
                    ))
                },
            )
            .optional()?
        else {
            continue;
        };
        if let Some(&dt) = msg_out.channel_max_dates.get(&ch_id) {
            last_msg_ms = Some(last_msg_ms.map_or(dt, |cur| cur.max(dt)));
        }
        let valid_local_mid = match local_mid {
            Some(mid)
                if channel_msg_exists
                    .query_row(params![&mid[..], &ch_id[..]], |x| x.get::<_, bool>(0))? =>
            {
                Some(mid)
            }
            _ => None,
        };
        let (merged_sort, merged_mid, merged_rem) = if let Some(staged) =
            ch_res.staged_read_state.get(&ch_id)
        {
            let remapped_mid = staged
                .last_read_message_id
                .map(|m| remap_id(&msg_out.message_id_map, m));
            let valid_staged_mid = match remapped_mid {
                Some(mid)
                    if channel_msg_exists
                        .query_row(params![&mid[..], &ch_id[..]], |x| x.get::<_, bool>(0))? =>
                {
                    Some(mid)
                }
                _ => None,
            };
            let (ms, mm) = merge_read_watermark(
                (local_sort, valid_local_mid),
                (staged.last_read_sort_date_ms, valid_staged_mid),
            );
            let mr = match (local_sort, staged.last_read_sort_date_ms) {
                (Some(a), Some(b)) if b > a => staged.has_unread_reminder,
                (Some(a), Some(b)) if a > b => local_rem,
                (None, Some(_)) => staged.has_unread_reminder,
                (Some(_), None) => local_rem,
                _ => local_rem || staged.has_unread_reminder,
            };
            (ms, mm, mr)
        } else {
            (local_sort, valid_local_mid, local_rem)
        };
        tx.execute(
            "UPDATE main.channels
             SET last_read_sort_date_ms = ?2,
                 last_read_message_id = ?3,
                 has_unread_reminder = ?4,
                 last_message_date_ms = ?5
             WHERE id = ?1;",
            params![
                &ch_id[..],
                merged_sort,
                merged_mid.as_ref().map(|b| &b[..]),
                i64::from(merged_rem),
                last_msg_ms,
            ],
        )?;
        recompute_channel_stats_after_commit(tx, &ch_id, last_msg_ms, merged_sort, merged_mid)?;
    }

    let mut all_rooms = room_memberships.touched_ids.clone();
    all_rooms.extend(rm_out.touched_rooms.iter().copied());
    for rid in all_rooms {
        ctx.check_cancel()?;
        let Some((local_sort, local_mid, local_rem, mut last_msg_ms)) = tx
            .query_row(
                "SELECT last_read_sort_date_ms, last_read_message_id, has_unread_reminder,
                        last_message_date_ms
                 FROM main.room_memberships WHERE id = ?1 LIMIT 1;",
                [&rid[..]],
                |r| {
                    Ok((
                        r.get::<_, Option<i64>>(0)?,
                        crate::db::opt_blob_uuid(r, 1)?,
                        r.get::<_, i64>(2)? != 0,
                        r.get::<_, Option<i64>>(3)?,
                    ))
                },
            )
            .optional()?
        else {
            continue;
        };
        if let Some(&dt) = rm_out.room_max_dates.get(&rid) {
            last_msg_ms = Some(last_msg_ms.map_or(dt, |cur| cur.max(dt)));
        }
        let valid_local_mid = match local_mid {
            Some(mid)
                if room_msg_exists
                    .query_row(params![&mid[..], &rid[..]], |x| x.get::<_, bool>(0))? =>
            {
                Some(mid)
            }
            _ => None,
        };
        let (merged_sort, merged_mid, merged_rem) =
            if let Some(staged) = room_memberships.staged_read_state.get(&rid) {
                let remapped_mid = staged
                    .last_read_message_id
                    .map(|m| remap_id(&rm_out.room_message_id_map, m));
                let valid_staged_mid = match remapped_mid {
                    Some(mid)
                        if room_msg_exists
                            .query_row(params![&mid[..], &rid[..]], |x| x.get::<_, bool>(0))? =>
                    {
                        Some(mid)
                    }
                    _ => None,
                };
                let (ms, mm) = merge_read_watermark(
                    (local_sort, valid_local_mid),
                    (staged.last_read_sort_date_ms, valid_staged_mid),
                );
                let mr = match (local_sort, staged.last_read_sort_date_ms) {
                    (Some(a), Some(b)) if b > a => staged.has_unread_reminder,
                    (Some(a), Some(b)) if a > b => local_rem,
                    (None, Some(_)) => staged.has_unread_reminder,
                    (Some(_), None) => local_rem,
                    _ => local_rem || staged.has_unread_reminder,
                };
                (ms, mm, mr)
            } else {
                (local_sort, valid_local_mid, local_rem)
            };
        tx.execute(
            "UPDATE main.room_memberships
             SET last_read_sort_date_ms = ?2,
                 last_read_message_id = ?3,
                 has_unread_reminder = ?4,
                 last_message_date_ms = ?5
             WHERE id = ?1;",
            params![
                &rid[..],
                merged_sort,
                merged_mid.as_ref().map(|b| &b[..]),
                i64::from(merged_rem),
                last_msg_ms,
            ],
        )?;
        recompute_room_stats_after_commit(tx, &rid, last_msg_ms, merged_sort, merged_mid)?;
    }

    Ok(())
}

struct ParentPathInfo {
    is_incoming: bool,
    canonical_path: Option<Vec<u8>>,
    rssi: Option<i64>,
    extras: HashSet<Vec<u8>>,
}

fn load_parent_info<'a>(
    cache: &'a mut HashMap<UuidBytes, ParentPathInfo>,
    tx: &Transaction<'_>,
    msg_id: UuidBytes,
) -> Result<Option<&'a mut ParentPathInfo>, BackupError> {
    match cache.entry(msg_id) {
        Entry::Occupied(entry) => Ok(Some(entry.into_mut())),
        Entry::Vacant(entry) => {
            let row: Option<(i64, Option<Vec<u8>>, Option<i64>)> = tx
                .query_row(
                    "SELECT direction_raw_value, path_nodes, rssi FROM main.messages WHERE id = ?1;",
                    [&msg_id[..]],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
                .optional()?;
            let Some((dir, path_nodes, rssi)) = row else {
                return Ok(None);
            };
            let mut extras = HashSet::new();
            for_each_row(
                tx,
                "SELECT path_nodes FROM main.message_repeats WHERE message_id = ?1;",
                [&msg_id[..]],
                |r| {
                    extras.insert(r.get(0)?);
                    Ok(())
                },
            )?;
            Ok(Some(entry.insert(ParentPathInfo {
                is_incoming: dir == 0,
                canonical_path: path_nodes,
                rssi,
                extras,
            })))
        }
    }
}

fn commit_repeats_and_reactions(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    contact_id_map: &HashMap<UuidBytes, UuidBytes>,
    valid_contacts: &HashSet<UuidBytes>,
    ch_res: &StagedChannelResolution,
    msg_out: &CommitMessagesOutput,
) -> Result<(), BackupError> {
    let mut parent_cache: HashMap<UuidBytes, ParentPathInfo> = HashMap::new();
    let mut affected_messages: HashSet<UuidBytes> = HashSet::new();
    let mut promoted = 0usize;

    let mut upd_msg_path = tx.prepare(
        "UPDATE main.messages SET path_nodes = ?2, path_length = ?3, rssi = ?4 WHERE id = ?1;",
    )?;
    let mut upd_msg_rssi = tx.prepare("UPDATE main.messages SET rssi = ?2 WHERE id = ?1;")?;
    let mut rep_owner =
        tx.prepare("SELECT message_id FROM main.message_repeats WHERE id = ?1 LIMIT 1;")?;
    let mut rep_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.message_repeats WHERE id = ?1);")?;
    let ins_rep_sql = format!(
        "INSERT OR IGNORE INTO main.message_repeats ({MESSAGE_REPEAT_SELECT_COLS})
         VALUES (
             ?1, ?2, ?3, ?4, ?5, ?6, ?7,
             CASE WHEN ?8 IS NOT NULL
                   AND EXISTS(SELECT 1 FROM main.local_rx_log_entries rx WHERE rx.id = ?8)
                   AND NOT EXISTS(SELECT 1 FROM main.message_repeats mr WHERE mr.rx_log_entry_id = ?8)
                  THEN ?8 ELSE NULL END
         );"
    );
    let mut ins_repeat = tx.prepare(&ins_rep_sql)?;

    let mut fill_rssi =
        |parent: &mut ParentPathInfo, id: UuidBytes, r: Option<i64>| -> Result<(), BackupError> {
            if parent.rssi.is_none()
                && let Some(rr) = r
            {
                parent.rssi = Some(rr);
                upd_msg_rssi.execute(params![&id[..], rr])?;
            }
            Ok(())
        };
    for skipped in &msg_out.skipped_incoming_paths {
        ctx.check_cancel()?;
        let local_id = skipped.local_id;
        if !msg_out.all_message_ids.contains(&local_id) {
            continue;
        }
        let Some(parent) = load_parent_info(&mut parent_cache, tx, local_id)? else {
            continue;
        };
        if !parent.is_incoming {
            continue;
        }
        if parent.canonical_path.is_none() {
            fill_rssi(parent, local_id, skipped.rssi)?;
            if let Some(fp) = &skipped.path_nodes {
                upd_msg_path.execute(params![
                    &local_id[..],
                    fp,
                    skipped.path_length,
                    parent.rssi
                ])?;
                parent.canonical_path = Some(fp.clone());
                affected_messages.insert(local_id);
            }
        } else if skipped.path_nodes.as_deref() == parent.canonical_path.as_deref() {
            fill_rssi(parent, local_id, skipped.rssi)?;
        } else if let Some(fp) = &skipped.path_nodes
            && parent.extras.insert(fp.clone())
        {
            let derived = derive_message_repeat_id(
                &local_id,
                (skipped.path_length as i8) as u8,
                fp,
                skipped.created_at_ms,
                None,
                0,
            );
            let rid = disambiguate_id(&mut rep_exists, &NS_MESSAGE_REPEAT, derived)?;
            ins_repeat.execute(params![
                &rid[..],
                &local_id[..],
                skipped.created_at_ms,
                fp,
                skipped.path_length,
                skipped.snr,
                skipped.rssi,
                Option::<&[u8]>::None
            ])?;
            promoted += 1;
            affected_messages.insert(local_id);
        }
    }

    let (mut rep_ins, mut rep_skip, mut rep_drop) = (0usize, 0usize, 0usize);
    let mut exists_matching_repeat = tx.prepare(
        "SELECT EXISTS(
             SELECT 1 FROM main.message_repeats
             WHERE message_id = ?1 AND received_at_ms = ?2 AND path_nodes = ?3 AND path_length = ?4
         );",
    )?;
    let sel_rep_sql = format!(
        "SELECT {MESSAGE_REPEAT_SELECT_COLS} FROM staging.message_repeats ORDER BY rowid ASC;"
    );
    for_each_row(tx, &sel_rep_sql, [], |r| {
        ctx.check_cancel()?;
        let (id, raw_mid) = (staged_blob_16(r, 0)?, staged_blob_16(r, 1)?);
        if msg_out.dropped_message_ids.contains(&raw_mid) {
            rep_drop += 1;
            return Ok(());
        }
        let mid = remap_id(&msg_out.message_id_map, raw_mid);
        let (received_at_ms, path_nodes): (i64, Vec<u8>) = (r.get(2)?, r.get(3)?);
        let (path_len, snr, rssi, rx_id): (i64, Option<f64>, Option<i64>, Option<UuidBytes>) =
            (r.get(4)?, r.get(5)?, r.get(6)?, staged_opt_blob_16(r, 7)?);
        if !msg_out.all_message_ids.contains(&mid) {
            rep_skip += 1;
            return Ok(());
        }
        let existing_owner: Option<UuidBytes> = rep_owner
            .query_row([&id[..]], |x| crate::db::blob_uuid(x, 0))
            .optional()?;
        let owner_mismatch = match existing_owner {
            Some(owner_mid) if owner_mid == mid => {
                rep_skip += 1;
                return Ok(());
            }
            Some(_) => true,
            None => false,
        };
        if (owner_mismatch || mid != raw_mid)
            && exists_matching_repeat.query_row(
                params![&mid[..], received_at_ms, &path_nodes, path_len],
                |x| x.get::<_, bool>(0),
            )?
        {
            rep_skip += 1;
            return Ok(());
        }
        if let Some(parent) = load_parent_info(&mut parent_cache, tx, mid)?
            && parent.is_incoming
        {
            if parent.canonical_path.as_deref() == Some(path_nodes.as_slice()) {
                fill_rssi(parent, mid, rssi)?;
                rep_skip += 1;
                return Ok(());
            }
            if !parent.extras.insert(path_nodes.clone()) {
                rep_skip += 1;
                return Ok(());
            }
        }
        let target_rep_id = if !owner_mismatch && mid == raw_mid {
            id
        } else {
            let derived = derive_message_repeat_id(
                &mid,
                (path_len as i8) as u8,
                &path_nodes,
                received_at_ms,
                rx_id.as_ref(),
                0,
            );
            disambiguate_id(&mut rep_exists, &NS_MESSAGE_REPEAT, derived)?
        };
        if ins_repeat.execute(params![
            &target_rep_id[..],
            &mid[..],
            received_at_ms,
            &path_nodes,
            path_len,
            snr,
            rssi,
            rx_id.as_ref().map(|b| &b[..])
        ])? > 0
        {
            affected_messages.insert(mid);
            rep_ins += 1;
        } else {
            rep_skip += 1;
        }
        Ok(())
    })?;
    ctx.result.record(
        BackupModelKind::MessageRepeats,
        rep_ins + promoted,
        0,
        rep_skip,
        rep_drop,
    );
    commit_reactions_and_recompute(
        tx,
        ctx,
        contact_id_map,
        valid_contacts,
        ch_res,
        msg_out,
        &mut affected_messages,
    )
}

type DatagramBucketKey = (UuidBytes, UuidBytes, u16, Vec<u8>);
type DatagramBuckets = HashMap<DatagramBucketKey, Vec<(u32, UuidBytes)>>;

fn load_stored_datagrams(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    ch_id: UuidBytes,
) -> Result<DatagramBuckets, BackupError> {
    let mut buckets = DatagramBuckets::new();
    for_each_row(
        tx,
        "SELECT m.id, m.text, m.timestamp, m.created_at_ms, m.sender_timestamp, m.sender_node_name, m.payload_kind,
                (SELECT mb.data FROM main.media_blobs mb WHERE mb.sha256 = m.media_sha256)
         FROM main.messages m
         WHERE m.channel_id = ?1 AND m.radio_id = ?2 AND m.direction_raw_value = 0 AND m.payload_kind != 'text';",
        params![&ch_id[..], &radio_id[..]],
        |r| {
            let id = main_blob_16(r, 0)?;
            let text: String = r.get(1)?;
            let raw_ts = clamp_u32(r.get(2)?);
            let created_at_ms: i64 = r.get(3)?;
            let ts = if raw_ts == 0 {
                ms_to_unix_secs_floor(created_at_ms)
            } else {
                raw_ts
            };
            let sts: Option<u32> = r.get::<_, Option<i64>>(4)?.map(clamp_u32);
            let sender: Option<String> = r.get(5)?;
            let payload_kind_raw: String = r.get(6)?;
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)?;
            let media_blob: Option<Vec<u8>> = r.get(7)?;
            if let Some((dt, blob)) = extract_datagram_payload(
                payload_kind,
                media_blob.as_deref(),
                &text,
                ts,
                sts,
                sender.as_deref(),
            ) {
                buckets
                    .entry((*radio_id, ch_id, dt, blob))
                    .or_default()
                    .push((ts, id));
            }
            Ok(())
        },
    )?;
    Ok(buckets)
}

#[derive(Default)]
struct CommitRoomMessagesOutput {
    room_message_id_map: HashMap<UuidBytes, UuidBytes>,
    room_max_dates: HashMap<UuidBytes, i64>,
    touched_rooms: BTreeSet<UuidBytes>,
}

fn commit_room_messages(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    membership_id_map: &HashMap<UuidBytes, UuidBytes>,
    all_membership_ids: &HashSet<UuidBytes>,
) -> Result<CommitRoomMessagesOutput, BackupError> {
    let pre_existing_main_rows = table_row_count(tx, "SELECT COUNT(*) FROM main.room_messages;")?;
    let staged_rows = table_row_count(tx, "SELECT COUNT(*) FROM staging.room_messages;")?;
    let bulk_fts = should_bulk_rebuild_fts(staged_rows, pre_existing_main_rows);
    if bulk_fts {
        tx.execute_batch(
            "DROP TRIGGER IF EXISTS main.trg_room_messages_fts_ai;
             DROP TRIGGER IF EXISTS main.trg_room_messages_fts_ad;
             DROP TRIGGER IF EXISTS main.trg_room_messages_fts_au;",
        )?;
    }

    let mut replay_stmt = tx.prepare(
        "SELECT id, timestamp, author_kind, author_key_prefix, text
         FROM main.room_messages
         WHERE room_membership_id = ?1 AND deduplication_key = ?2;",
    )?;
    let mut rm_dk_exists = tx.prepare(
        "SELECT EXISTS(SELECT 1 FROM main.room_messages WHERE room_membership_id = ?1 AND deduplication_key = ?2);",
    )?;
    let mut rm_owner = tx.prepare(
        "SELECT room_membership_id, deduplication_key FROM main.room_messages WHERE id = ?1 LIMIT 1;",
    )?;
    let mut rm_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.room_messages WHERE id = ?1);")?;
    let mut ins = tx.prepare(
        "INSERT OR IGNORE INTO main.room_messages (
             admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name,
             text, timestamp, created_at_ms, deduplication_key, status, ack_code, round_trip_time,
             retry_attempt, max_retry_attempts, failure_seen, has_inline_media,
             searchable_text_override, updated_at_ms
         )
         SELECT ?4, ?3, ?2, author_kind, author_key_prefix, author_name,
                text, timestamp, created_at_ms, ?5, status, ack_code, round_trip_time,
                retry_attempt, max_retry_attempts, failure_seen, has_inline_media,
                searchable_text_override, updated_at_ms
         FROM staging.room_messages WHERE rowid = ?1;",
    )?;

    let (mut inserted, mut skipped) = (0usize, 0usize);
    let mut seq = read_admitted_seq_high_water_tx(tx)?;
    let mut out = CommitRoomMessagesOutput::default();
    for_each_row(
        tx,
        "SELECT rowid, id, room_membership_id, created_at_ms, deduplication_key, timestamp, author_kind, author_key_prefix, text FROM staging.room_messages ORDER BY timestamp ASC, created_at_ms ASC, id ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let id = staged_blob_16(r, 1)?;
            let raw_mid = staged_blob_16(r, 2)?;
            let mid = remap_id(membership_id_map, raw_mid);
            let created_at_ms: i64 = r.get(3)?;
            let dedup_key: String = r.get(4)?;
            let ts: u32 = r.get(5)?;
            let author_kind: String = r.get(6)?;
            let author_prefix: Option<Vec<u8>> = r.get(7)?;
            let text: String = r.get(8)?;
            let is_from_self = author_kind == "self_local";
            if !all_membership_ids.contains(&mid) {
                skipped += 1;
                return Ok(());
            }
            let fallback_dk = if is_from_self {
                outgoing_room_message_dedup_key(&mid, created_at_ms, &id)
            } else {
                crate::store::rooms::canonical_remote_room_dedup_key(
                    &mid,
                    ts,
                    author_prefix.as_deref(),
                    &text,
                )
            };
            let mut replay_id: Option<UuidBytes> = None;
            let probes: [&str; 2] = [dedup_key.as_str(), fallback_dk.as_str()];
            for (idx, probe_dk) in probes.iter().enumerate() {
                if probe_dk.is_empty() || (idx == 1 && *probe_dk == probes[0]) {
                    continue;
                }
                let mut rows = replay_stmt.query(params![&mid[..], *probe_dk])?;
                while let Some(existing) = rows.next()? {
                    let ex_id = main_blob_16(existing, 0)?;
                    let ex_ts: u32 = existing.get(1)?;
                    let ex_kind: String = existing.get(2)?;
                    let ex_prefix: Option<Vec<u8>> = existing.get(3)?;
                    let ex_text: String = existing.get(4)?;
                    if ex_ts == ts
                        && ex_kind == author_kind
                        && ex_prefix == author_prefix
                        && ex_text.as_bytes() == text.as_bytes()
                    {
                        replay_id = Some(ex_id);
                        break;
                    }
                }
                if replay_id.is_some() {
                    break;
                }
            }
            if let Some(ex_id) = replay_id {
                if ex_id != id {
                    out.room_message_id_map.insert(id, ex_id);
                }
                skipped += 1;
                return Ok(());
            }
            let existing_by_id: Option<(UuidBytes, String)> = rm_owner
                .query_row([&id[..]], |x| {
                    Ok((crate::db::blob_uuid(x, 0)?, x.get::<_, String>(1)?))
                })
                .optional()?;
            let id_taken = match existing_by_id {
                Some((owner_mid, existing_dk)) if owner_mid == mid && existing_dk != dedup_key => {
                    skipped += 1;
                    return Ok(());
                }
                Some(_) => true,
                None => false,
            };
            let effective_dk = if mid == raw_mid
                && !dedup_key.is_empty()
                && !rm_dk_exists.query_row(params![&mid[..], dedup_key.as_str()], |x| {
                    x.get::<_, bool>(0)
                })? {
                dedup_key
            } else if !rm_dk_exists.query_row(params![&mid[..], fallback_dk.as_str()], |x| {
                x.get::<_, bool>(0)
            })? {
                fallback_dk
            } else if !dedup_key.is_empty()
                && !rm_dk_exists.query_row(params![&mid[..], dedup_key.as_str()], |x| {
                    x.get::<_, bool>(0)
                })?
            {
                dedup_key
            } else {
                let mut n = 1u32;
                loop {
                    let cand = format!("{fallback_dk}#dup:{n}");
                    if !rm_dk_exists
                        .query_row(params![&mid[..], cand.as_str()], |x| x.get::<_, bool>(0))?
                    {
                        break cand;
                    }
                    n = n.saturating_add(1);
                }
            };
            let target_id = if mid == raw_mid && !id_taken {
                id
            } else {
                let derived = derive_room_message_id(&mid, &effective_dk);
                disambiguate_id(&mut rm_exists, &NS_ROOM_MESSAGE, derived)?
            };
            seq += 1;
            let admitted_seq = seq;
            if ins.execute(params![
                rowid,
                &mid[..],
                &target_id[..],
                admitted_seq,
                effective_dk.as_str()
            ])? == 0
            {
                seq -= 1;
                skipped += 1;
                return Ok(());
            }
            if target_id != id {
                out.room_message_id_map.insert(id, target_id);
            }
            out.touched_rooms.insert(mid);
            bump_max_date(&mut out.room_max_dates, mid, created_at_ms);
            inserted += 1;
            Ok(())
        },
    )?;

    if inserted > 0 {
        bump_admitted_seq_high_water_tx(tx, seq)?;
    }

    if bulk_fts {
        tx.execute_batch(ROOM_MESSAGES_FTS_TRIGGERS_DDL)?;
        if inserted > 0 {
            tx.execute_batch(
                "INSERT INTO main.room_messages_fts(room_messages_fts) VALUES ('rebuild');",
            )?;
        }
    }
    ctx.result
        .record(BackupModelKind::RoomMessages, inserted, 0, skipped, 0);
    Ok(out)
}

fn commit_saved_trace_paths(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    let mut find_existing_path = tx.prepare(
        "SELECT id, is_auto_return, updated_at_ms FROM main.saved_trace_paths WHERE radio_id = ?1 AND path_bytes = ?2 AND hash_width = ?3 LIMIT 1;",
    )?;
    let mut upd_path_meta = tx.prepare(
        "UPDATE main.saved_trace_paths
         SET is_auto_return = CASE WHEN is_auto_return = 0 AND ?2 = 1 THEN 1 ELSE is_auto_return END,
             updated_at_ms = MAX(updated_at_ms, ?3)
         WHERE id = ?1;",
    )?;
    let mut path_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.saved_trace_paths WHERE id = ?1);")?;
    let mut run_owner =
        tx.prepare("SELECT saved_path_id FROM main.trace_path_runs WHERE id = ?1 LIMIT 1;")?;
    let mut run_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.trace_path_runs WHERE id = ?1);")?;
    let mut exists_matching_run = tx.prepare(
        "SELECT EXISTS(
             SELECT 1 FROM main.trace_path_runs r
             JOIN staging.trace_path_runs s ON s.rowid = ?1
             WHERE r.saved_path_id = ?2
               AND r.run_at_ms = s.run_at_ms
               AND r.success = s.success
               AND r.round_trip_ms = s.round_trip_ms
               AND r.hops_data = s.hops_data
               AND r.end_snr IS s.end_snr
         );",
    )?;
    let mut sel_runs = tx.prepare(
        "SELECT rowid, id FROM staging.trace_path_runs WHERE saved_path_id = ?1 ORDER BY rowid ASC;",
    )?;
    let mut ins_path = tx.prepare(
        "INSERT INTO main.saved_trace_paths (id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms, updated_at_ms)
         SELECT ?3, ?2, name, path_bytes, hash_width, is_auto_return, created_at_ms, updated_at_ms
         FROM staging.saved_trace_paths WHERE rowid = ?1;",
    )?;
    let mut ins_run = tx.prepare(
        "INSERT OR IGNORE INTO main.trace_path_runs (id, saved_path_id, run_at_ms, success, round_trip_ms, hops_data, end_snr)
         SELECT ?3, ?2, run_at_ms, success, round_trip_ms, hops_data, end_snr
         FROM staging.trace_path_runs WHERE rowid = ?1;",
    )?;

    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, path_bytes, hash_width, is_auto_return, updated_at_ms FROM staging.saved_trace_paths ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, id) = (r.get::<_, i64>(0)?, staged_blob_16(r, 1)?);
            let raw_rid = staged_blob_16(r, 2)?;
            let Some(rid) = ctx.resolve_radio(raw_rid) else {
                skipped += 1;
                return Ok(());
            };
            let (path_bytes, hash_width, staged_auto_return, staged_updated_ms): (
                Vec<u8>,
                i64,
                bool,
                i64,
            ) = (r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?);
            let existing = find_existing_path
                .query_row(params![&rid[..], &path_bytes, hash_width], |x| {
                    Ok((
                        crate::db::blob_uuid(x, 0)?,
                        x.get::<_, bool>(1)?,
                        x.get::<_, i64>(2)?,
                    ))
                })
                .optional()?;
            let (target_path_id, is_existing, updated_meta) = match existing {
                Some((eid, local_auto_return, local_updated_ms)) => {
                    let upgraded = !local_auto_return && staged_auto_return;
                    if upgraded || staged_updated_ms > local_updated_ms {
                        upd_path_meta.execute(params![
                            &eid[..],
                            i64::from(staged_auto_return),
                            staged_updated_ms
                        ])?;
                    }
                    (eid, true, upgraded)
                }
                None => {
                    let id_taken: bool = path_exists.query_row([&id[..]], |x| x.get(0))?;
                    let target_id = if rid == raw_rid && !id_taken {
                        id
                    } else {
                        let derived = derive_trace_path_id(&rid, &path_bytes, hash_width as u8);
                        disambiguate_id(&mut path_exists, &NS_TRACE_PATH, derived)?
                    };
                    ins_path.execute(params![rowid, &rid[..], &target_id[..]])?;
                    inserted += 1;
                    (target_id, false, false)
                }
            };
            let (mut appended, mut r_rows) = (false, sel_runs.query([&id[..]])?);
            while let Some(rr) = r_rows.next()? {
                let run_rowid: i64 = rr.get(0)?;
                let run_id = staged_blob_16(rr, 1)?;
                let existing_run_owner: Option<UuidBytes> = run_owner
                    .query_row([&run_id[..]], |x| crate::db::blob_uuid(x, 0))
                    .optional()?;
                let target_run_id = match existing_run_owner {
                    Some(owner) if owner == target_path_id => continue,
                    Some(_) => {
                        if exists_matching_run
                            .query_row(params![run_rowid, &target_path_id[..]], |x| {
                                x.get::<_, bool>(0)
                            })?
                        {
                            continue;
                        }
                        let derived = uuid_v5_parts(&NS_TRACE_PATH, &[&target_path_id, &run_id]);
                        disambiguate_id(&mut run_exists, &NS_TRACE_PATH, derived)?
                    }
                    None => run_id,
                };
                if ins_run.execute(params![run_rowid, &target_path_id[..], &target_run_id[..]])? > 0
                {
                    appended = true;
                }
            }
            if is_existing {
                if appended || updated_meta {
                    merged += 1;
                } else {
                    skipped += 1;
                }
            }
            Ok(())
        },
    )?;
    ctx.result.record(
        BackupModelKind::SavedTracePaths,
        inserted,
        merged,
        skipped,
        0,
    );
    Ok(())
}

fn commit_blocked_senders(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    let mut exists_id =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.blocked_channel_senders WHERE id = ?1);")?;
    let mut find_existing = tx.prepare(
        "SELECT id, blocked_at_ms FROM main.blocked_channel_senders WHERE radio_id = ?1 AND name = ?2 LIMIT 1;",
    )?;
    let mut upd_min =
        tx.prepare("UPDATE main.blocked_channel_senders SET blocked_at_ms = ?2 WHERE id = ?1;")?;
    let mut ins = tx.prepare(
        "INSERT INTO main.blocked_channel_senders (id, name, radio_id, blocked_at_ms)
         VALUES (?1, ?2, ?3, ?4);",
    )?;
    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    for_each_row(
        tx,
        "SELECT radio_id, name, blocked_at_ms FROM staging.blocked_channel_senders ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 0)?) else {
                skipped += 1;
                return Ok(());
            };
            let name: String = r.get(1)?;
            let blocked_at_ms: i64 = r.get(2)?;
            if let Some((existing_id, local_blocked_at_ms)) = find_existing
                .query_row(params![&rid[..], &name], |x| {
                    Ok((crate::db::blob_uuid(x, 0)?, x.get::<_, i64>(1)?))
                })
                .optional()?
            {
                if blocked_at_ms < local_blocked_at_ms {
                    upd_min.execute(params![&existing_id[..], blocked_at_ms])?;
                    merged += 1;
                } else {
                    skipped += 1;
                }
                return Ok(());
            }
            let derived = derive_blocked_channel_sender_id(&rid, &name);
            let target_id = disambiguate_id(&mut exists_id, &NS_BLOCKED_SENDER, derived)?;
            ins.execute(params![&target_id[..], &name, &rid[..], blocked_at_ms])?;
            inserted += 1;
            Ok(())
        },
    )?;
    ctx.result.record(
        BackupModelKind::BlockedChannelSenders,
        inserted,
        merged,
        skipped,
        0,
    );
    Ok(())
}

fn remap_text_rules_pref_value(
    val: &mut serde_json::Value,
    radio_map: &BTreeMap<RadioId, RadioId>,
    contact_id_map: &HashMap<UuidBytes, UuidBytes>,
    channel_by_staged_id: &HashMap<(UuidBytes, UuidBytes), UuidBytes>,
    membership_id_map: &HashMap<UuidBytes, UuidBytes>,
) -> bool {
    let mut changed = false;
    match val {
        serde_json::Value::Array(items) => {
            for item in items {
                changed |= remap_text_rules_pref_value(
                    item,
                    radio_map,
                    contact_id_map,
                    channel_by_staged_id,
                    membership_id_map,
                );
            }
        }
        serde_json::Value::Object(map) => {
            let mut resolved_radio: Option<UuidBytes> = None;
            for key in ["radioId", "radio_id"] {
                if let Some(serde_json::Value::String(raw)) = map.get_mut(key)
                    && let Some(parsed) = parse_uuid(raw)
                {
                    let mapped = radio_map
                        .get(&RadioId(parsed))
                        .map(|r| r.0)
                        .unwrap_or(parsed);
                    resolved_radio = Some(mapped);
                    if mapped != parsed {
                        *raw = format_uuid_upper(&mapped);
                        changed = true;
                    }
                }
            }
            for key in ["conversationId", "conversation_id"] {
                if let Some(serde_json::Value::String(raw)) = map.get_mut(key)
                    && let Some(parsed) = parse_uuid(raw)
                {
                    let remapped = contact_id_map
                        .get(&parsed)
                        .or_else(|| {
                            resolved_radio.and_then(|rid| channel_by_staged_id.get(&(rid, parsed)))
                        })
                        .or_else(|| {
                            channel_by_staged_id
                                .iter()
                                .find_map(|(&(_, cid), v)| (cid == parsed).then_some(v))
                        })
                        .or_else(|| membership_id_map.get(&parsed))
                        .copied();
                    if let Some(mapped) = remapped
                        && mapped != parsed
                    {
                        *raw = format_uuid_upper(&mapped);
                        changed = true;
                    }
                }
            }
            for child in map.values_mut() {
                changed |= remap_text_rules_pref_value(
                    child,
                    radio_map,
                    contact_id_map,
                    channel_by_staged_id,
                    membership_id_map,
                );
            }
        }
        _ => {}
    }
    changed
}

fn commit_text_rules_and_preferences(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    contact_id_map: &HashMap<UuidBytes, UuidBytes>,
    channel_by_staged_id: &HashMap<(UuidBytes, UuidBytes), UuidBytes>,
    membership_id_map: &HashMap<UuidBytes, UuidBytes>,
) -> Result<(), BackupError> {
    let mut next_sort_order: i64 = tx.query_row(
        "SELECT COALESCE(MAX(sort_order) + 1, 0) FROM main.text_rules;",
        [],
        |r| r.get(0),
    )?;
    let mut find_rule_by_id =
        tx.prepare("SELECT updated_at_ms FROM main.text_rules WHERE id = ?1 LIMIT 1;")?;
    let mut find_rule_by_natural = tx.prepare(
        "SELECT id, updated_at_ms FROM main.text_rules
         WHERE phrase = ?1 AND look_in = ?2 AND match_kind = ?3 LIMIT 1;",
    )?;
    let mut upd_rule_by_id = tx.prepare(
        "UPDATE main.text_rules
         SET phrase = ?2, look_in = ?3, match_kind = ?4, updated_at_ms = ?5
         WHERE id = ?1;",
    )?;
    let mut upd_rule_ts =
        tx.prepare("UPDATE main.text_rules SET updated_at_ms = ?2 WHERE id = ?1;")?;
    let mut ins_rule = tx.prepare(
        "INSERT INTO main.text_rules (id, phrase, look_in, match_kind, sort_order, updated_at_ms)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6);",
    )?;
    for_each_row(
        tx,
        "SELECT id, phrase, look_in, match_kind, updated_at_ms FROM staging.text_rules ORDER BY sort_order ASC, rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let id = staged_blob_16(r, 0)?;
            let phrase: String = r.get(1)?;
            let look_in: String = r.get(2)?;
            let match_kind: String = r.get(3)?;
            let updated_at_ms: i64 = r.get(4)?;
            if phrase.trim().is_empty()
                || !matches!(look_in.as_str(), "message" | "sender" | "message_or_sender")
                || !matches!(match_kind.as_str(), "contains" | "whole_field")
            {
                return Ok(());
            }
            if let Some(local_ts) = find_rule_by_id
                .query_row([&id[..]], |x| x.get::<_, i64>(0))
                .optional()?
            {
                if updated_at_ms > local_ts {
                    upd_rule_by_id.execute(params![
                        &id[..],
                        &phrase,
                        &look_in,
                        &match_kind,
                        updated_at_ms
                    ])?;
                }
                return Ok(());
            }
            if let Some((existing_id, local_ts)) = find_rule_by_natural
                .query_row(params![&phrase, &look_in, &match_kind], |x| {
                    Ok((crate::db::blob_uuid(x, 0)?, x.get::<_, i64>(1)?))
                })
                .optional()?
            {
                if updated_at_ms > local_ts {
                    upd_rule_ts.execute(params![&existing_id[..], updated_at_ms])?;
                }
                return Ok(());
            }
            ins_rule.execute(params![
                &id[..],
                &phrase,
                &look_in,
                &match_kind,
                next_sort_order,
                updated_at_ms
            ])?;
            next_sort_order += 1;
            Ok(())
        },
    )?;

    let mut find_pref =
        tx.prepare("SELECT updated_at_ms FROM main.user_preferences WHERE key = ?1 LIMIT 1;")?;
    let mut ins_pref = tx.prepare(
        "INSERT INTO main.user_preferences (key, value_json, updated_at_ms) VALUES (?1, ?2, ?3);",
    )?;
    let mut upd_pref = tx.prepare(
        "UPDATE main.user_preferences SET value_json = ?2, updated_at_ms = ?3 WHERE key = ?1;",
    )?;
    let mut del_legacy_meta = tx.prepare("DELETE FROM main.store_meta WHERE key = ?1;")?;
    for_each_row(
        tx,
        "SELECT key, value_json, updated_at_ms FROM staging.user_preferences ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let key: String = r.get(0)?;
            let raw_json: String = r.get(1)?;
            let updated_at_ms: i64 = r.get(2)?;
            if key.is_empty() {
                return Ok(());
            }
            let value_json = if key.starts_with("text_rules")
                && raw_json.trim_start().starts_with(['{', '['])
                && let Ok(mut parsed) = serde_json::from_str::<serde_json::Value>(&raw_json)
                && remap_text_rules_pref_value(
                    &mut parsed,
                    ctx.radio_map,
                    contact_id_map,
                    channel_by_staged_id,
                    membership_id_map,
                ) {
                serde_json::to_string(&parsed).unwrap_or(raw_json)
            } else {
                raw_json
            };
            let wrote = match find_pref
                .query_row([key.as_str()], |x| x.get::<_, i64>(0))
                .optional()?
            {
                None => {
                    ins_pref.execute(params![&key, &value_json, updated_at_ms])?;
                    true
                }
                Some(local_ts) if updated_at_ms > local_ts => {
                    upd_pref.execute(params![&key, &value_json, updated_at_ms])?;
                    true
                }
                Some(_) => false,
            };
            if wrote && key.starts_with("text_rules_selection.") {
                del_legacy_meta.execute([key.as_str()])?;
            }
            Ok(())
        },
    )?;
    Ok(())
}

fn is_valid_gps_fix(lat: f64, lon: f64) -> bool {
    lat.is_finite()
        && lon.is_finite()
        && (-90.0..=90.0).contains(&lat)
        && (-180.0..=180.0).contains(&lon)
        && (lat != 0.0 || lon != 0.0)
}

fn commit_node_snapshots(tx: &Transaction<'_>, ctx: &mut CommitCtx<'_>) -> Result<(), BackupError> {
    let mut snap_owner = tx.prepare(
        "SELECT self_radio_id FROM main.local_node_status_snapshots WHERE id = ?1 LIMIT 1;",
    )?;
    let mut snap_exists =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.local_node_status_snapshots WHERE id = ?1);")?;
    let mut find_by_ts = tx.prepare(
        "SELECT EXISTS(
             SELECT 1 FROM main.local_node_status_snapshots
             WHERE timestamp_ms = ?1
               AND node_public_key = ?2
               AND self_radio_id IS ?3
               AND sample_kind = ?4
         );",
    )?;
    let ins_sql = format!(
        "INSERT INTO main.local_node_status_snapshots ({SNAPSHOT_SELECT_COLS})
         SELECT ?3, timestamp_ms, node_public_key, ?2, sample_kind, battery_millivolts, last_snr, last_rssi, noise_floor, uptime_seconds, rx_airtime_seconds, packets_sent, packets_received, receive_errors, sent_direct, sent_flood, received_direct, received_flood, direct_duplicates, flood_duplicates, posted_count, post_push_count, neighbor_snapshots_json, telemetry_entries_json, latitude, longitude, altitude
         FROM staging.node_status_snapshots WHERE rowid = ?1;"
    );
    let mut ins = tx.prepare(&ins_sql)?;

    let (mut inserted, mut total) = (0usize, 0usize);
    for_each_row(
        tx,
        "SELECT rowid, id, timestamp_ms, node_public_key, self_radio_id, sample_kind FROM staging.node_status_snapshots ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            total += 1;
            let (rowid, id): (i64, UuidBytes) = (r.get(0)?, staged_blob_16(r, 1)?);
            let owner = match staged_opt_blob_16(r, 4)? {
                Some(in_owner) => {
                    let Some(&mapped) = ctx.radio_map.get(&RadioId(in_owner)) else {
                        return Ok(());
                    };
                    if !ctx.valid_radios.contains(&mapped.0) {
                        return Ok(());
                    }
                    Some(mapped.0)
                }
                None => None,
            };
            let ts_ms: i64 = r.get(2)?;
            let pk: Vec<u8> = r.get(3)?;
            let sample_kind: String = r.get(5)?;
            let ts_key = node_status_snapshot_key_ms(ts_ms);
            let owner_param = owner.as_ref().map(|b| &b[..]);
            let duplicate: bool = find_by_ts
                .query_row(params![ts_key, &pk, owner_param, &sample_kind], |x| {
                    x.get(0)
                })?;
            if duplicate {
                return Ok(());
            }
            let existing_owner: Option<Option<UuidBytes>> = snap_owner
                .query_row([&id[..]], |x| crate::db::opt_blob_uuid(x, 0))
                .optional()?;
            let target_id = match existing_owner {
                Some(ex_owner) if ex_owner == owner => return Ok(()),
                Some(_) => {
                    let owner_bytes = owner.as_ref().map(|b| b.as_slice()).unwrap_or(&[]);
                    let derived = uuid_v5_parts(
                        &NS_RADIO,
                        &[
                            &id,
                            owner_bytes,
                            &pk,
                            &ts_key.to_be_bytes(),
                            sample_kind.as_bytes(),
                        ],
                    );
                    disambiguate_id(&mut snap_exists, &NS_RADIO, derived)?
                }
                None => id,
            };
            ins.execute(params![rowid, owner_param, &target_id[..]])?;
            inserted += 1;
            Ok(())
        },
    )?;
    ctx.result.record(
        BackupModelKind::NodeStatusSnapshots,
        inserted,
        0,
        total - inserted,
        0,
    );
    Ok(())
}

fn commit_discovered_nodes(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    struct StagedDiscovered {
        rowid: i64,
        pk: Vec<u8>,
        name: String,
        last_heard_ms: i64,
        lat: f64,
        lon: f64,
        out_path_length: u8,
        out_path: Vec<u8>,
    }

    let mut best_new_by_key: HashMap<(UuidBytes, Vec<u8>), StagedDiscovered> = HashMap::new();
    let mut skipped = 0usize;
    for_each_row(
        tx,
        "SELECT rowid, radio_id, public_key, name, last_heard_ms, latitude, longitude, out_path_length, out_path FROM staging.discovered_nodes ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 1)?) else {
                skipped += 1;
                return Ok(());
            };
            let pk: Vec<u8> = r.get(2)?;
            if pk.len() != 32 {
                skipped += 1;
                return Ok(());
            }
            let rowid: i64 = r.get(0)?;
            let last_heard_ms: i64 = r.get(4)?;
            let name = utf8_prefix(&r.get::<_, String>(3)?, MAX_USABLE_NAME_BYTES).to_owned();
            let (lat, lon): (f64, f64) = (r.get(5)?, r.get(6)?);
            let (lat, lon) = if is_valid_gps_fix(lat, lon) {
                (lat, lon)
            } else {
                (0.0, 0.0)
            };
            let raw_len =
                u8::try_from(r.get::<_, i64>(7)?).unwrap_or(meshcore::FLOOD_PATH_LEN_SENTINEL);
            let mut out_path: Vec<u8> = r.get(8)?;
            out_path.truncate(MAX_PATH_BYTES);
            let sanitized_path = MeshPath::from_wire_lossy(raw_len, &out_path);
            let out_path_length = sanitized_path.encoded_len();
            if sanitized_path.is_flood() {
                out_path.clear();
            }
            let candidate = StagedDiscovered {
                rowid,
                pk: pk.clone(),
                name,
                last_heard_ms,
                lat,
                lon,
                out_path_length,
                out_path,
            };
            match best_new_by_key.entry((rid, pk)) {
                Entry::Vacant(e) => {
                    e.insert(candidate);
                }
                Entry::Occupied(mut e) => {
                    skipped += 1;
                    if last_heard_ms > e.get().last_heard_ms {
                        e.insert(candidate);
                    }
                }
            }
            Ok(())
        },
    )?;

    if best_new_by_key.is_empty() {
        ctx.result
            .record(BackupModelKind::DiscoveredNodes, 0, 0, skipped, 0);
        return Ok(());
    }

    let mut committed_by_radio = HashMap::new();
    for_each_row(
        tx,
        "SELECT radio_id, public_key FROM main.local_discovered_nodes;",
        [],
        |r| {
            let rid = main_blob_16(r, 0)?;
            *committed_by_radio.entry(rid).or_insert(0usize) += 1;
            if best_new_by_key.remove(&(rid, r.get(1)?)).is_some() {
                skipped += 1;
            }
            Ok(())
        },
    )?;

    let mut new_by_radio: HashMap<UuidBytes, Vec<StagedDiscovered>> = HashMap::new();
    for ((rid, _), node) in best_new_by_key {
        new_by_radio.entry(rid).or_default().push(node);
    }
    let mut exists_dn =
        tx.prepare("SELECT EXISTS(SELECT 1 FROM main.local_discovered_nodes WHERE id = ?1);")?;
    let ins_sql = format!(
        "INSERT INTO main.local_discovered_nodes ({DISCOVERED_NODE_SELECT_COLS})
         SELECT ?1, ?2, public_key, ?3, type_raw_value, last_heard_ms, last_advert_timestamp, ?4, ?5, ?6, ?7, inbound_hop_count, inbound_hop_advert_timestamp
         FROM staging.discovered_nodes WHERE rowid = ?8;"
    );
    let mut ins = tx.prepare(&ins_sql)?;
    let (mut inserted, mut dropped) = (0usize, 0usize);
    for (rid, mut items) in new_by_radio {
        let room =
            MAX_DISCOVERED_NODES.saturating_sub(committed_by_radio.get(&rid).copied().unwrap_or(0));
        items.sort_by(|a, b| {
            b.last_heard_ms
                .cmp(&a.last_heard_ms)
                .then_with(|| a.rowid.cmp(&b.rowid))
        });
        dropped += items.len().saturating_sub(room);
        items.truncate(room);
        items.sort_by_key(|n| n.rowid);
        for node in items {
            ctx.check_cancel()?;
            let derived = derive_discovered_node_id(&rid, &node.pk);
            let new_id = disambiguate_id(&mut exists_dn, &NS_DISCOVERED_NODE, derived)?;
            ins.execute(params![
                &new_id[..],
                &rid[..],
                &node.name,
                node.lat,
                node.lon,
                i64::from(node.out_path_length),
                &node.out_path[..],
                node.rowid
            ])?;
            inserted += 1;
        }
    }
    ctx.result.record(
        BackupModelKind::DiscoveredNodes,
        inserted,
        0,
        skipped,
        dropped,
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::backup::{
        export::{ExportMetadata, export_backup},
        stage::{BackupLimits, stage_backup_reader_with_limits},
    };
    use crate::channel_slots::PUBLIC_CHANNEL_SECRET;
    use crate::codec::uuid_v5::{
        derive_blocked_channel_sender_id, derive_channel_id, derive_contact_id, derive_radio_id,
        derive_remote_admin_target_id, derive_room_membership_id,
    };
    use crate::db::StoragePaths;
    use base64::{Engine as _, engine::general_purpose::STANDARD as B64};
    use flate2::{Compression, read::DeflateDecoder, write::DeflateEncoder};
    use serde_json::{Value, json};
    use std::io::{Cursor, Read, Write};
    use tempfile::TempDir;

    fn deflate_json(val: &Value) -> Vec<u8> {
        let raw = serde_json::to_vec(val).unwrap();
        let mut enc = DeflateEncoder::new(Vec::new(), Compression::default());
        enc.write_all(&raw).unwrap();
        enc.finish().unwrap()
    }

    fn inflate_bytes(compressed: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        DeflateDecoder::new(compressed)
            .read_to_end(&mut out)
            .unwrap();
        out
    }

    fn assert_raw_json_keys_sorted(bytes: &[u8]) {
        let s = std::str::from_utf8(bytes).unwrap();
        let mut stack: Vec<Option<String>> = Vec::new();
        let mut chars = s.chars().peekable();
        let skip_ws = |it: &mut std::iter::Peekable<std::str::Chars<'_>>| {
            while it.peek().is_some_and(|c| c.is_whitespace()) {
                it.next();
            }
        };
        let read_str = |it: &mut std::iter::Peekable<std::str::Chars<'_>>| -> String {
            assert_eq!(it.next(), Some('"'));
            let mut out = String::new();
            while let Some(c) = it.next() {
                if c == '\\' {
                    if let Some(esc) = it.next() {
                        out.push(esc);
                    }
                } else if c == '"' {
                    break;
                } else {
                    out.push(c);
                }
            }
            out
        };
        let mut expect_key = false;
        while let Some(&c) = chars.peek() {
            match c {
                '{' => {
                    chars.next();
                    stack.push(None);
                    skip_ws(&mut chars);
                    expect_key = chars.peek() != Some(&'}');
                }
                '}' => {
                    chars.next();
                    stack.pop();
                    expect_key = false;
                }
                ',' => {
                    chars.next();
                    skip_ws(&mut chars);
                    if stack.last().is_some() && chars.peek() == Some(&'"') {
                        let mut clone = chars.clone();
                        let _ = read_str(&mut clone);
                        skip_ws(&mut clone);
                        expect_key = clone.peek() == Some(&':');
                    } else {
                        expect_key = false;
                    }
                }
                '"' if expect_key => {
                    let key = read_str(&mut chars);
                    skip_ws(&mut chars);
                    assert_eq!(chars.next(), Some(':'));
                    if let Some(prev) = stack.last_mut().unwrap().replace(key.clone()) {
                        assert!(
                            prev < key,
                            "v3 JSON key order violated: {prev:?} before {key:?}"
                        );
                    }
                    expect_key = false;
                }
                '"' => {
                    let _ = read_str(&mut chars);
                }
                _ => {
                    chars.next();
                }
            }
        }
    }

    #[test]
    fn v3_export_stage_commit_roundtrip_all_new_tables_ms_precision_and_no_admitted_seq_rewrite() {
        let tmp = TempDir::new().unwrap();
        let src = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("src"))).unwrap();
        let cancel = AtomicBool::new(false);

        let pk_new = [0x11u8; 32];
        let pk_old = [0x22u8; 32];
        let radio_id = derive_radio_id(&pk_new);
        let contact_pk = [0x33u8; 32];
        let contact_id = derive_contact_id(&radio_id, &contact_pk);
        let ops_secret = [0xAAu8; 16];
        let pub_ch_id = derive_channel_id(&radio_id, &PUBLIC_CHANNEL_SECRET);
        let ops_ch_id = derive_channel_id(&radio_id, &ops_secret);
        let room_pk = [0x44u8; 32];
        let room_id = derive_room_membership_id(&radio_id, &room_pk);
        let dm_msg_id = derive_message_id(&radio_id, "dm:pk33:1700000010:hello");
        let media_bytes = b"mco-image-binary-payload-v3".to_vec();
        let media_sha = sha256_bytes(&media_bytes);
        let ch_msg_id = derive_message_id(&radio_id, "ch:ops:1700000011:img");
        let room_msg_id = derive_room_message_id(&room_id, "rm:1700000012:hi");
        let blocked_id = derive_blocked_channel_sender_id(&radio_id, "SpamBot");
        let rule_id = [0x77u8; 16];

        src.with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (
                    radio_id, public_key, node_name, firmware_version, firmware_version_string,
                    manufacturer_name, build_date, max_contacts, max_channels, frequency,
                    bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                    latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                    telemetry_mode_loc, telemetry_mode_env, advert_location_policy,
                    config_updated_at_ms, user_updated_at_ms
                 ) VALUES (?1, ?2, 'OpsRadio', 14, 'v1.19', 'Heltec', '2026-01-01', 100, 8, 869525, 250000, 10, 5, 14, 20, 37.77, -122.42, 0, 2, 2, 0, 0, 0, 1700000002345, 1700000003456);",
                params![&radio_id[..], &pk_new[..]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, 'paired', 987654, 1700000001234, 1700000000);",
                params![&radio_id[..]],
            )?;
            tx.execute(
                "INSERT INTO radio_key_aliases (public_key, radio_id, recorded_at_ms) VALUES (?1, ?2, 1700000000123);",
                params![&pk_old[..], &radio_id[..]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_ble_endpoints (radio_id, transport_kind, ble_address, display_name)
                 VALUES (?1, 'bluetooth_mac', X'AABBCCDDEEFF', 'SecretBLE');",
                params![&radio_id[..]],
            )?;
            tx.execute(
                "INSERT INTO radio_wifi_endpoints (radio_id, host, host_norm, port, display_name, sort_order, updated_at_ms)
                 VALUES (?1, '192.168.4.1', '192.168.4.1', 5000, 'OpsWiFi', 0, 1700000004567);",
                params![&radio_id[..]],
            )?;
            tx.execute(
                "INSERT INTO contacts (
                    id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path,
                    last_advert_timestamp, latitude, longitude, rf_last_modified_secs, last_heard_timestamp,
                    is_blocked, is_muted, is_pinned, last_message_date_ms, unread_count, unread_mention_count,
                    text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id, has_unread_reminder
                 ) VALUES (?1, ?2, ?3, 'Alice', 1, 0, 255, X'', 1700000000, 0.0, 0.0, 1700000000, 1700000000, 0, 0, 0, 1700000010789, 0, 0, 'on', 1700000009999, 1700000010789, ?4, 1);",
                params![&contact_id[..], &radio_id[..], &contact_pk[..], &dm_msg_id[..]],
            )?;
            tx.execute(
                "INSERT INTO channels (
                    id, radio_id, name, secret, canonical_secret, kind, last_message_date_ms,
                    unread_count, unread_mention_count, notification_level, is_pinned, flood_scope,
                    text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id, has_unread_reminder
                 ) VALUES (?1, ?2, 'Public', ?3, ?3, 'public', NULL, 0, 0, 2, 0, 'inherit', NULL, 100, NULL, NULL, 0);",
                params![&pub_ch_id[..], &radio_id[..], &PUBLIC_CHANNEL_SECRET[..]],
            )?;
            tx.execute(
                "INSERT INTO channels (
                    id, radio_id, name, secret, canonical_secret, kind, last_message_date_ms,
                    unread_count, unread_mention_count, notification_level, is_pinned, flood_scope,
                    text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id, has_unread_reminder
                 ) VALUES (?1, ?2, '#ops', ?3, ?3, 'private', 1700000011456, 0, 0, 1, 1, 'inherit', 'on', 200, 1700000011456, ?4, 0);",
                params![&ops_ch_id[..], &radio_id[..], &ops_secret[..], &ch_msg_id[..]],
            )?;
            tx.execute(
                "INSERT INTO radio_channel_slots (radio_id, slot_index, channel_id, updated_at_ms)
                 VALUES (?1, 0, ?2, 1700000001111), (?1, 1, ?3, 1700000002222);",
                params![&radio_id[..], &pub_ch_id[..], &ops_ch_id[..]],
            )?;
            tx.execute(
                "INSERT INTO room_memberships (
                    id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value,
                    last_connected_ms, unread_count, notification_level, is_pinned, last_message_date_ms,
                    text_rules_override, user_updated_at_ms, last_read_sort_date_ms, last_read_message_id, has_unread_reminder
                 ) VALUES (?1, ?2, ?3, 'Lobby', 0.0, 0.0, 1, 1700000003333, 0, 2, 0, 1700000012654, 'on', 300, 1700000012654, ?4, 0);",
                params![&room_id[..], &radio_id[..], &room_pk[..], &room_msg_id[..]],
            )?;
            tx.execute(
                "INSERT INTO local_room_sync_cursors (room_membership_id, last_sync_timestamp_secs) VALUES (?1, 42000);",
                params![&room_id[..]],
            )?;
            tx.execute(
                "INSERT INTO media_blobs (sha256, media_kind, byte_len, created_at_ms, data)
                 VALUES (?1, 'mco_image', ?2, 1700000011456, ?3);",
                params![&media_sha[..], media_bytes.len() as i64, &media_bytes[..]],
            )?;
            tx.execute(
                "INSERT INTO messages (
                    admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms,
                    sort_date_ms, direction_raw_value, status, text_type_raw_value, path_length,
                    heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key,
                    contains_self_mention, mention_seen, failure_seen, timestamp_corrected,
                    region_scope_matches_json, transport_raw_value, payload_kind, media_sha256,
                    has_wire_send_time, has_inline_media, updated_at_ms
                 ) VALUES (1, ?1, ?2, ?3, NULL, 'hello dm', 1700000010, 1700000010789, 1700000010789, 0, 'received', 0, 1, 0, 1, 0, 0, 'dm:pk33:1700000010:hello', 0, 0, 0, 0, '[]', 0, 'text', NULL, 0, 0, 1700000010789);",
                params![&dm_msg_id[..], &radio_id[..], &contact_id[..]],
            )?;
            tx.execute(
                "INSERT INTO messages (
                    admitted_seq, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms,
                    sort_date_ms, direction_raw_value, status, text_type_raw_value, path_length,
                    heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key,
                    contains_self_mention, mention_seen, failure_seen, timestamp_corrected,
                    region_scope_matches_json, transport_raw_value, payload_kind, media_sha256,
                    has_wire_send_time, has_inline_media, updated_at_ms
                 ) VALUES (2, ?1, ?2, NULL, ?3, '', 1700000011, 1700000011456, 1700000011456, 0, 'received', 0, 1, 0, 1, 0, 0, 'ch:ops:1700000011:img', 0, 0, 0, 0, '[]', 1, 'mco_image', ?4, 1, 0, 1700000011456);",
                params![&ch_msg_id[..], &radio_id[..], &ops_ch_id[..], &media_sha[..]],
            )?;
            tx.execute(
                "INSERT INTO room_messages (
                    admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name,
                    text, timestamp, created_at_ms, deduplication_key, status, retry_attempt,
                    max_retry_attempts, failure_seen, has_inline_media, updated_at_ms
                 ) VALUES (3, ?1, ?2, 'remote', X'01020304', 'Bob', 'hi room', 1700000012, 1700000012654, 'rm:1700000012:hi', 'received', 0, 0, 0, 0, 1700000012654);",
                params![&room_msg_id[..], &room_id[..]],
            )?;
            tx.execute(
                "INSERT INTO blocked_channel_senders (id, name, radio_id, blocked_at_ms)
                 VALUES (?1, 'SpamBot', ?2, 1700000005321);",
                params![&blocked_id[..], &radio_id[..]],
            )?;
            tx.execute(
                "INSERT INTO text_rules (id, phrase, look_in, match_kind, sort_order, updated_at_ms)
                 VALUES (?1, 'ALERT', 'message', 'contains', 0, 1700000006789);",
                params![&rule_id[..]],
            )?;
            tx.execute(
                "INSERT INTO user_preferences (key, value_json, updated_at_ms)
                 VALUES ('text_rules_selection.public_channel', '\"fixed\"', 1700000007890),
                        ('custom.theme', '\"dark\"', 1700000007891);",
                [],
            )?;
            Ok(())
        })
        .unwrap();

        let meta = ExportMetadata {
            export_date: 1_750_000_000.5,
            app_version: "2.0.0".to_owned(),
            app_build: "100".to_owned(),
            user_defaults: None,
        };
        let mut exported = Vec::new();
        export_backup(&src, &mut exported, &meta, &cancel).unwrap();
        let raw_json = inflate_bytes(&exported);
        assert_raw_json_keys_sorted(&raw_json);

        let root: Value = serde_json::from_slice(&raw_json).unwrap();
        assert_eq!(root["version"], 3);
        assert_eq!(root["exportDateMs"], 1_750_000_000_500i64);
        assert!(root.get("exportDate").is_none());
        let dev0 = root["devices"][0].as_object().unwrap();
        for stripped in [
            "blePin",
            "frequency",
            "txPower",
            "bandwidth",
            "latitude",
            "longitude",
            "endpoints",
            "pairingState",
        ] {
            assert!(
                !dev0.contains_key(stripped),
                "v3 device must strip {stripped}"
            );
        }
        assert_eq!(dev0["lastConnectedMs"], 1_700_000_001_234i64);
        assert_eq!(root["radioKeyAliases"].as_array().unwrap().len(), 1);
        assert_eq!(root["radioWifiEndpoints"].as_array().unwrap().len(), 1);
        assert_eq!(root["radioChannelSlots"].as_array().unwrap().len(), 2);
        assert_eq!(root["mediaBlobs"].as_array().unwrap().len(), 1);
        assert_eq!(root["textRules"].as_array().unwrap().len(), 1);
        assert_eq!(root["userPreferences"].as_array().unwrap().len(), 2);

        let dst = SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("dst"))).unwrap();
        let staged = stage_backup_reader_with_limits(
            Cursor::new(&exported),
            tmp.path(),
            &cancel,
            BackupLimits::default(),
        )
        .unwrap();
        let res = commit_staged_backup(&dst, staged, 1_750_000_010, None, &cancel).unwrap();
        assert_eq!(
            res.channel_slots_affected_by_import
                .get(&radio_id)
                .cloned()
                .unwrap_or_default(),
            BTreeSet::from([0u8, 1u8])
        );

        dst.with_read(|conn| {
            let alias_ts: i64 = conn.query_row(
                "SELECT recorded_at_ms FROM radio_key_aliases WHERE public_key = ?1 AND radio_id = ?2;",
                params![&pk_old[..], &radio_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(alias_ts, 1_700_000_000_123);
            let ble_cnt: i64 = conn.query_row("SELECT COUNT(*) FROM local_radio_ble_endpoints;", [], |r| r.get(0))?;
            assert_eq!(ble_cnt, 0);
            let wifi_host: String = conn.query_row(
                "SELECT host FROM radio_wifi_endpoints WHERE radio_id = ?1;",
                [&radio_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(wifi_host, "192.168.4.1");
            let cursor_secs: i64 = conn.query_row(
                "SELECT last_sync_timestamp_secs FROM local_room_sync_cursors WHERE room_membership_id = ?1;",
                [&room_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(cursor_secs, 42_000);
            let dm_created: i64 = conn.query_row(
                "SELECT created_at_ms FROM messages WHERE id = ?1;",
                [&dm_msg_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(dm_created, 1_700_000_010_789);
            let blob_len: i64 = conn.query_row(
                "SELECT byte_len FROM media_blobs WHERE sha256 = ?1;",
                [&media_sha[..]],
                |r| r.get(0),
            )?;
            assert_eq!(blob_len, media_bytes.len() as i64);
            let (c_wm, c_mid, c_rem): (Option<i64>, Option<Vec<u8>>, i64) = conn.query_row(
                "SELECT last_read_sort_date_ms, last_read_message_id, has_unread_reminder FROM contacts WHERE id = ?1;",
                [&contact_id[..]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            assert_eq!(c_wm, Some(1_700_000_010_789));
            assert_eq!(c_mid.as_deref(), Some(&dm_msg_id[..]));
            assert_eq!(c_rem, 1);
            let blocked_ts: i64 = conn.query_row(
                "SELECT blocked_at_ms FROM blocked_channel_senders WHERE id = ?1;",
                [&blocked_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(blocked_ts, 1_700_000_005_321);
            let rule_phrase: String = conn.query_row(
                "SELECT phrase FROM text_rules WHERE id = ?1;",
                [&rule_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(rule_phrase, "ALERT");
            let pref_val: String = conn.query_row(
                "SELECT value_json FROM user_preferences WHERE key = 'text_rules_selection.public_channel';",
                [],
                |r| r.get(0),
            )?;
            assert_eq!(pref_val, "\"fixed\"");
            Ok(())
        })
        .unwrap();

        let dst2 =
            SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("dst2"))).unwrap();
        let existing_dm_id = derive_message_id(&radio_id, "dm:local:existing");
        let existing_rm_id = derive_room_message_id(&room_id, "rm:local:existing");
        let local_slot0_ch = derive_channel_id(&radio_id, &[0xBBu8; 16]);
        dst2.with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (
                    radio_id, public_key, node_name, firmware_version, firmware_version_string,
                    manufacturer_name, build_date, max_contacts, max_channels, frequency,
                    bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                    latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                    telemetry_mode_loc, telemetry_mode_env, advert_location_policy
                 ) VALUES (?1, ?2, 'LocalRadio', 14, 'v1.19', 'Heltec', '', 100, 8, 915000, 250000, 10, 5, 20, 20, 0.0, 0.0, 0, 2, 2, 0, 0, 0);",
                params![&radio_id[..], &pk_new[..]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, 'paired', 0, 1700000099000, 0);",
                params![&radio_id[..]],
            )?;
            tx.execute(
                "INSERT INTO contacts (id, radio_id, public_key, name, type_raw_value, flags, out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs, last_heard_timestamp, is_blocked, is_muted, is_pinned, unread_count, unread_mention_count, last_read_sort_date_ms, last_read_message_id)
                 VALUES (?1, ?2, ?3, 'Alice', 1, 0, 255, X'', 0, 0.0, 0.0, 0, 0, 0, 0, 0, 0, 0, 1700000099999, ?4);",
                params![&contact_id[..], &radio_id[..], &contact_pk[..], &existing_dm_id[..]],
            )?;
            tx.execute(
                "INSERT INTO messages (admitted_seq, id, radio_id, contact_id, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, path_length, heard_repeats, send_count, retry_attempt, max_retry_attempts, deduplication_key, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, region_scope_matches_json, transport_raw_value, payload_kind, has_wire_send_time, has_inline_media)
                 VALUES (41, ?1, ?2, ?3, 'newer local dm', 1700000099, 1700000099999, 1700000099999, 0, 'received', 0, 1, 0, 1, 0, 0, 'dm:local:existing', 0, 0, 0, 0, '[]', 0, 'text', 0, 0);",
                params![&existing_dm_id[..], &radio_id[..], &contact_id[..]],
            )?;
            tx.execute(
                "INSERT INTO channels (id, radio_id, name, secret, canonical_secret, kind, unread_count, unread_mention_count, notification_level, is_pinned, flood_scope)
                 VALUES (?1, ?2, 'LocalSlot0', ?3, ?3, 'private', 0, 0, 2, 0, 'inherit'),
                        (?4, ?2, '#ops', ?5, ?5, 'private', 0, 0, 2, 0, 'inherit');",
                params![&local_slot0_ch[..], &radio_id[..], &[0xBBu8; 16][..], &ops_ch_id[..], &ops_secret[..]],
            )?;
            tx.execute(
                "INSERT INTO radio_channel_slots (radio_id, slot_index, channel_id, updated_at_ms)
                 VALUES (?1, 0, ?2, 100), (?1, 3, ?3, 100);",
                params![&radio_id[..], &local_slot0_ch[..], &ops_ch_id[..]],
            )?;
            tx.execute(
                "INSERT INTO room_memberships (id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value, unread_count, notification_level, is_pinned)
                 VALUES (?1, ?2, ?3, 'Lobby', 0.0, 0.0, 1, 0, 2, 0);",
                params![&room_id[..], &radio_id[..], &room_pk[..]],
            )?;
            tx.execute(
                "INSERT INTO local_room_sync_cursors (room_membership_id, last_sync_timestamp_secs) VALUES (?1, 10000);",
                params![&room_id[..]],
            )?;
            tx.execute(
                "INSERT INTO room_messages (admitted_seq, id, room_membership_id, author_kind, author_key_prefix, author_name, text, timestamp, created_at_ms, deduplication_key, status, retry_attempt, max_retry_attempts, failure_seen, has_inline_media)
                 VALUES (42, ?1, ?2, 'remote', X'05060708', 'Carol', 'newer local room', 1700000099, 1700000099999, 'rm:local:existing', 'received', 0, 0, 0, 0);",
                params![&existing_rm_id[..], &room_id[..]],
            )?;
            tx.execute(
                "INSERT INTO blocked_channel_senders (id, name, radio_id, blocked_at_ms)
                 VALUES (?1, 'SpamBot', ?2, 1700000999000);",
                params![&blocked_id[..], &radio_id[..]],
            )?;
            tx.execute(
                "INSERT OR REPLACE INTO store_meta (key, value) VALUES ('admitted_seq_high_water', '42');",
                [],
            )?;
            Ok(())
        })
        .unwrap();

        let staged2 = stage_backup_reader_with_limits(
            Cursor::new(&exported),
            tmp.path(),
            &cancel,
            BackupLimits::default(),
        )
        .unwrap();
        let res2 = commit_staged_backup(&dst2, staged2, 1_750_000_020, None, &cancel).unwrap();
        assert!(
            res2.channel_slots_affected_by_import.is_empty(),
            "occupied slot 0 and already-slotted #ops must not be overwritten or marked affected"
        );
        dst2.with_read(|conn| {
            let existing_dm_seq: i64 = conn.query_row(
                "SELECT admitted_seq FROM messages WHERE id = ?1;",
                [&existing_dm_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(existing_dm_seq, 41, "existing message admitted_seq must never be rewritten");
            let existing_rm_seq: i64 = conn.query_row(
                "SELECT admitted_seq FROM room_messages WHERE id = ?1;",
                [&existing_rm_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(existing_rm_seq, 42, "existing room message admitted_seq must never be rewritten");
            let c_wm: Option<i64> = conn.query_row(
                "SELECT last_read_sort_date_ms FROM contacts WHERE id = ?1;",
                [&contact_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(c_wm, Some(1_700_000_099_999), "MAX watermark merge keeps newer local");
            let cursor_secs: i64 = conn.query_row(
                "SELECT last_sync_timestamp_secs FROM local_room_sync_cursors WHERE room_membership_id = ?1;",
                [&room_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(cursor_secs, 42_000, "MAX cursor merge advances from 10000 to 42000");
            let blocked_ts: i64 = conn.query_row(
                "SELECT blocked_at_ms FROM blocked_channel_senders WHERE id = ?1;",
                [&blocked_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(blocked_ts, 1_700_000_005_321, "MIN blocked_at_ms merge preserves earliest block");
            Ok(())
        })
        .unwrap();
    }

    #[test]
    fn v3_media_blob_integrity_rejections() {
        let tmp = TempDir::new().unwrap();
        let cancel = AtomicBool::new(false);
        let data = b"hello-blob".to_vec();
        let good_sha = sha256_bytes(&data);
        let bad_sha = [0xFFu8; 32];
        let rid = format_uuid_upper(&derive_radio_id(&[0x55u8; 32]));
        let mid = format_uuid_upper(&derive_message_id(&derive_radio_id(&[0x55u8; 32]), "dk:1"));

        let base = |blobs: Value, msgs: Value| {
            json!({
                "appBuild": "1",
                "appVersion": "2.0.0",
                "blockedChannelSenders": [],
                "channels": [],
                "contacts": [],
                "devices": [],
                "discoveredNodes": [],
                "exportDateMs": 1_750_000_000_000i64,
                "manifest": {
                    "blockedChannelSenderCount": 0,
                    "channelCount": 0,
                    "contactCount": 0,
                    "deviceCount": 0,
                    "discoveredNodeCount": 0,
                    "mediaBlobCount": blobs.as_array().unwrap().len(),
                    "messageCount": msgs.as_array().unwrap().len(),
                    "messageRepeatCount": 0,
                    "nodeStatusSnapshotCount": 0,
                    "radioChannelSlotCount": 0,
                    "radioKeyAliasCount": 0,
                    "radioWifiEndpointCount": 0,
                    "reactionCount": 0,
                    "remoteAdminTargetCount": 0,
                    "roomMembershipCount": 0,
                    "roomMessageCount": 0,
                    "savedTracePathCount": 0,
                    "textRuleCount": 0,
                    "userPreferenceCount": 0
                },
                "mediaBlobs": blobs,
                "messageRepeats": [],
                "messages": msgs,
                "nodeStatusSnapshots": [],
                "radioChannelSlots": [],
                "radioKeyAliases": [],
                "radioWifiEndpoints": [],
                "reactions": [],
                "remoteAdminTargets": [],
                "roomMemberships": [],
                "roomMessages": [],
                "savedTracePaths": [],
                "textRules": [],
                "userPreferences": [],
                "version": 3
            })
        };

        let sha_mismatch = base(
            json!([{
                "byteLen": data.len(),
                "createdAtMs": 1000,
                "data": B64.encode(&data),
                "mediaKind": "mco_image",
                "sha256": B64.encode(bad_sha)
            }]),
            json!([]),
        );
        assert!(matches!(
            stage_backup_reader_with_limits(
                Cursor::new(deflate_json(&sha_mismatch)),
                tmp.path(),
                &cancel,
                BackupLimits::default(),
            ),
            Err(BackupError::CorruptedManifest)
        ));

        let len_mismatch = base(
            json!([{
                "byteLen": data.len() + 1,
                "createdAtMs": 1000,
                "data": B64.encode(&data),
                "mediaKind": "mco_image",
                "sha256": B64.encode(good_sha)
            }]),
            json!([]),
        );
        assert!(matches!(
            stage_backup_reader_with_limits(
                Cursor::new(deflate_json(&len_mismatch)),
                tmp.path(),
                &cancel,
                BackupLimits::default(),
            ),
            Err(BackupError::CorruptedManifest)
        ));

        let bad_kind = base(
            json!([{
                "byteLen": data.len(),
                "createdAtMs": 1000,
                "data": B64.encode(&data),
                "mediaKind": "png",
                "sha256": B64.encode(good_sha)
            }]),
            json!([]),
        );
        assert!(matches!(
            stage_backup_reader_with_limits(
                Cursor::new(deflate_json(&bad_kind)),
                tmp.path(),
                &cancel,
                BackupLimits::default(),
            ),
            Err(BackupError::InvalidFile)
        ));

        let msg_with_sha = json!([{
            "containsSelfMention": false,
            "createdAtMs": 1000,
            "deduplicationKey": "dk:1",
            "direction": 0,
            "heardRepeats": 0,
            "id": mid,
            "maxRetryAttempts": 0,
            "mediaSha256": B64.encode(good_sha),
            "mentionSeen": false,
            "pathLength": 1,
            "payloadKind": "mcoImage",
            "radioID": rid,
            "retryAttempt": 0,
            "sendCount": 1,
            "sortDateMs": 1000,
            "status": "received",
            "text": "",
            "textType": 0,
            "timestamp": 1,
            "timestampCorrected": false
        }]);
        let valid_with_blob = base(
            json!([{
                "byteLen": data.len(),
                "createdAtMs": 1000,
                "data": B64.encode(&data),
                "mediaKind": "mco_image",
                "sha256": B64.encode(good_sha)
            }]),
            msg_with_sha.clone(),
        );
        assert!(
            stage_backup_reader_with_limits(
                Cursor::new(deflate_json(&valid_with_blob)),
                tmp.path(),
                &cancel,
                BackupLimits::default(),
            )
            .is_ok(),
            "positive witness: matching valid blob must stage cleanly"
        );

        let dangling_ref = base(json!([]), msg_with_sha);
        assert!(matches!(
            stage_backup_reader_with_limits(
                Cursor::new(deflate_json(&dangling_ref)),
                tmp.path(),
                &cancel,
                BackupLimits::default(),
            ),
            Err(BackupError::CorruptedManifest)
        ));
    }

    #[test]
    fn v1_v2_canonical_uuid_v5_pre_collapse_slots_alias_restore_and_media_upcast() {
        let tmp = TempDir::new().unwrap();
        let cancel = AtomicBool::new(false);
        let pk_old = [0x61u8; 32];
        let pk_new = [0x62u8; 32];
        let dev_old_raw = "11111111-1111-4111-8111-111111111111";
        let dev_new_raw = "22222222-2222-4222-8222-222222222222";
        let secret_a = [0xA1u8; 16];
        let secret_b = [0xB2u8; 16];
        let room_pk = [0x73u8; 32];
        let room_raw = "33333333-3333-4333-8333-333333333333";

        let v2_env = json!({
            "version": 2,
            "exportDate": 1_750_000_000.0,
            "appVersion": "1.9.0",
            "appBuild": "99",
            "manifest": {
                "deviceCount": 2,
                "contactCount": 0,
                "channelCount": 3,
                "messageCount": 4,
                "messageRepeatCount": 0,
                "reactionCount": 0,
                "remoteNodeSessionCount": 1,
                "roomMessageCount": 0,
                "savedTracePathCount": 0,
                "blockedChannelSenderCount": 0,
                "nodeStatusSnapshotCount": 0,
                "discoveredNodeCount": 0
            },
            "devices": [
                {
                    "id": "00000000-0000-4000-8000-000000000001",
                    "radioID": dev_old_raw,
                    "publicKey": B64.encode(pk_old),
                    "nodeName": "OldCopy",
                    "firmwareVersion": 14,
                    "firmwareVersionString": "v1.19",
                    "buildDate": "2025-12-01",
                    "manufacturerName": "Heltec",
                    "maxContacts": 100,
                    "maxChannels": 8,
                    "frequency": 915000,
                    "bandwidth": 250000,
                    "spreadingFactor": 10,
                    "codingRate": 5,
                    "txPower": 20,
                    "maxTxPower": 20,
                    "latitude": 0.0,
                    "longitude": 0.0,
                    "blePin": 0,
                    "manualAddContacts": false,
                    "multiAcks": 2,
                    "telemetryModeBase": 2,
                    "telemetryModeLoc": 0,
                    "telemetryModeEnv": 0,
                    "advertLocationPolicy": 0,
                    "lastConnected": 100.0,
                    "lastContactSync": 100,
                    "isActive": false,
                    "connectionMethods": []
                },
                {
                    "id": "00000000-0000-4000-8000-000000000002",
                    "radioID": dev_new_raw,
                    "publicKey": B64.encode(pk_old),
                    "nodeName": "WinnerCopy",
                    "firmwareVersion": 14,
                    "firmwareVersionString": "v1.19",
                    "buildDate": "2026-01-01",
                    "manufacturerName": "Heltec",
                    "maxContacts": 100,
                    "maxChannels": 8,
                    "frequency": 915000,
                    "bandwidth": 250000,
                    "spreadingFactor": 10,
                    "codingRate": 5,
                    "txPower": 20,
                    "maxTxPower": 20,
                    "latitude": 0.0,
                    "longitude": 0.0,
                    "blePin": 0,
                    "manualAddContacts": false,
                    "multiAcks": 2,
                    "telemetryModeBase": 2,
                    "telemetryModeLoc": 0,
                    "telemetryModeEnv": 0,
                    "advertLocationPolicy": 0,
                    "lastConnected": 200.0,
                    "lastContactSync": 200,
                    "isActive": true,
                    "connectionMethods": []
                }
            ],
            "contacts": [],
            "channels": [
                {
                    "id": "44444444-4444-4444-8444-444444444400",
                    "radioID": dev_old_raw,
                    "index": 0,
                    "name": "Public",
                    "secret": B64.encode([0u8; 16]),
                    "isEnabled": true,
                    "unreadCount": 0,
                    "isPinned": false
                },
                {
                    "id": "44444444-4444-4444-8444-444444444401",
                    "radioID": dev_old_raw,
                    "index": 1,
                    "name": "#alpha",
                    "secret": B64.encode(secret_a),
                    "isEnabled": true,
                    "unreadCount": 1,
                    "isPinned": false
                },
                {
                    "id": "44444444-4444-4444-8444-444444444402",
                    "radioID": dev_new_raw,
                    "index": 1,
                    "name": "#beta",
                    "secret": B64.encode(secret_b),
                    "isEnabled": true,
                    "unreadCount": 0,
                    "isPinned": false
                }
            ],
            "messages": [
                {
                    "id": "55555555-5555-4555-8555-555555555501",
                    "radioID": dev_old_raw,
                    "channelIndex": 1,
                    "text": "belongs to alpha read",
                    "timestamp": 1_700_000_100u32,
                    "createdAt": 1_700_000_100.0,
                    "sortDate": 1_700_000_100.0,
                    "direction": 0,
                    "status": 3,
                    "textType": 0,
                    "pathLength": 1,
                    "isRead": true,
                    "heardRepeats": 0,
                    "sendCount": 1,
                    "retryAttempt": 0,
                    "maxRetryAttempts": 0,
                    "linkPreviewFetched": false,
                    "containsSelfMention": false,
                    "mentionSeen": false,
                    "failureSeen": false,
                    "timestampCorrected": false
                },
                {
                    "id": "55555555-5555-4555-8555-555555555502",
                    "radioID": dev_old_raw,
                    "channelIndex": 1,
                    "text": "belongs to alpha unread",
                    "timestamp": 1_700_000_110u32,
                    "createdAt": 1_700_000_110.0,
                    "sortDate": 1_700_000_110.0,
                    "direction": 0,
                    "status": 3,
                    "textType": 0,
                    "pathLength": 1,
                    "isRead": false,
                    "heardRepeats": 0,
                    "sendCount": 1,
                    "retryAttempt": 0,
                    "maxRetryAttempts": 0,
                    "linkPreviewFetched": false,
                    "containsSelfMention": false,
                    "mentionSeen": false,
                    "failureSeen": false,
                    "timestampCorrected": false
                },
                {
                    "id": "55555555-5555-4555-8555-555555555503",
                    "radioID": dev_old_raw,
                    "channelIndex": 1,
                    "text": "outgoing after unread",
                    "timestamp": 1_700_000_120u32,
                    "createdAt": 1_700_000_120.0,
                    "sortDate": 1_700_000_120.0,
                    "direction": 1,
                    "status": 1,
                    "textType": 0,
                    "pathLength": 255,
                    "isRead": true,
                    "heardRepeats": 0,
                    "sendCount": 1,
                    "retryAttempt": 0,
                    "maxRetryAttempts": 0,
                    "linkPreviewFetched": false,
                    "containsSelfMention": false,
                    "mentionSeen": false,
                    "failureSeen": false,
                    "timestampCorrected": false
                },
                {
                    "id": "55555555-5555-4555-8555-555555555504",
                    "radioID": dev_new_raw,
                    "channelIndex": 1,
                    "text": "im3:g/5WjAL`NA",
                    "senderNodeName": "Ada",
                    "senderTimestamp": 0,
                    "deduplicationKey": "ch-1-mcoimg-03416461137a018d0042be01",
                    "timestamp": 1_700_000_130u32,
                    "createdAt": 1_700_000_130.0,
                    "sortDate": 1_700_000_130.0,
                    "direction": 0,
                    "status": 3,
                    "textType": 0,
                    "pathLength": 1,
                    "isRead": true,
                    "heardRepeats": 0,
                    "sendCount": 1,
                    "retryAttempt": 0,
                    "maxRetryAttempts": 0,
                    "linkPreviewFetched": false,
                    "containsSelfMention": false,
                    "mentionSeen": false,
                    "failureSeen": false,
                    "timestampCorrected": false
                }
            ],
            "messageRepeats": [],
            "reactions": [],
            "remoteNodeSessions": [
                {
                    "id": room_raw,
                    "radioID": dev_new_raw,
                    "publicKey": B64.encode(room_pk),
                    "name": "DualAdminRoom",
                    "role": 3,
                    "latitude": 0.0,
                    "longitude": 0.0,
                    "isConnected": false,
                    "permissionLevel": 2,
                    "unreadCount": 0,
                    "neighborCount": 0,
                    "lastSyncTimestamp": 77777
                }
            ],
            "roomMessages": [],
            "savedTracePaths": [],
            "blockedChannelSenders": [],
            "nodeStatusSnapshots": [],
            "discoveredNodes": []
        });

        let fresh =
            SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("fresh"))).unwrap();
        let staged = stage_backup_reader_with_limits(
            Cursor::new(deflate_json(&v2_env)),
            tmp.path(),
            &cancel,
            BackupLimits::default(),
        )
        .unwrap();
        let res = commit_staged_backup(&fresh, staged, 1_750_000_010, None, &cancel).unwrap();
        let canon_rid = derive_radio_id(&pk_old);
        let alpha_id = derive_channel_id(&canon_rid, &secret_a);
        let beta_id = derive_channel_id(&canon_rid, &secret_b);
        let pub_id = derive_channel_id(&canon_rid, &PUBLIC_CHANNEL_SECRET);
        let room_id = derive_room_membership_id(&canon_rid, &room_pk);
        let admin_id = derive_remote_admin_target_id(&canon_rid, &room_pk);
        assert_eq!(
            res.channel_slots_affected_by_import.get(&canon_rid),
            Some(&BTreeSet::from([0u8, 1u8]))
        );

        fresh.with_read(|conn| {
            let slot1_ch: Vec<u8> = conn.query_row(
                "SELECT channel_id FROM radio_channel_slots WHERE radio_id = ?1 AND slot_index = 1;",
                [&canon_rid[..]],
                |r| r.get(0),
            )?;
            assert_eq!(slot1_ch, beta_id.to_vec(), "winning device's slot 1 (#beta) binds slot 1");
            let slot0_ch: Vec<u8> = conn.query_row(
                "SELECT channel_id FROM radio_channel_slots WHERE radio_id = ?1 AND slot_index = 0;",
                [&canon_rid[..]],
                |r| r.get(0),
            )?;
            assert_eq!(slot0_ch, pub_id.to_vec(), "slot 0 Public heals to PUBLIC_CHANNEL_SECRET");
            let alpha_cnt: i64 = conn.query_row(
                "SELECT COUNT(*) FROM messages WHERE channel_id = ?1;",
                [&alpha_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(alpha_cnt, 3, "dev_old slot 1 messages must bind to #alpha pre-collapse");
            let alpha_unread: i64 = conn.query_row(
                "SELECT unread_count FROM channels WHERE id = ?1;",
                [&alpha_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(alpha_unread, 1, "outgoing isRead:true must not mark unread incoming as read");
            let (beta_cnt, has_media_sha): (i64, i64) = conn.query_row(
                "SELECT COUNT(*), COUNT(media_sha256) FROM messages WHERE channel_id = ?1;",
                [&beta_id[..]],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            assert_eq!((beta_cnt, has_media_sha), (1, 1), "inline im3: image upcasts into media_blobs");
            let blob_cnt: i64 = conn.query_row("SELECT COUNT(*) FROM media_blobs WHERE media_kind = 'mco_image';", [], |r| r.get(0))?;
            assert_eq!(blob_cnt, 1);
            let cursor_secs: i64 = conn.query_row(
                "SELECT last_sync_timestamp_secs FROM local_room_sync_cursors WHERE room_membership_id = ?1;",
                [&room_id[..]],
                |r| r.get(0),
            )?;
            assert_eq!(cursor_secs, 77_777, "v1/v2 lastSyncTimestamp must be preserved");
            let admin_exists: bool = conn.query_row(
                "SELECT EXISTS(SELECT 1 FROM remote_admin_targets WHERE id = ?1);",
                [&admin_id[..]],
                |r| r.get(0),
            )?;
            assert!(admin_exists, "dual Room+Admin session upcasts to remote_admin_targets UUIDv5");
            Ok(())
        })
        .unwrap();

        let rotated =
            SqliteStore::open(StoragePaths::with_single_dir(tmp.path().join("rotated"))).unwrap();
        let local_rid = derive_radio_id(&pk_new);
        rotated.with_write_tx(|tx| {
            tx.execute(
                "INSERT INTO radios (
                    radio_id, public_key, node_name, firmware_version, firmware_version_string,
                    manufacturer_name, build_date, max_contacts, max_channels, frequency,
                    bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power,
                    latitude, longitude, manual_add_contacts, multi_acks, telemetry_mode_base,
                    telemetry_mode_loc, telemetry_mode_env, advert_location_policy
                 ) VALUES (?1, ?2, 'RotatedLocal', 14, 'v1.19', 'Heltec', '', 100, 8, 915000, 250000, 10, 5, 20, 20, 0.0, 0.0, 0, 2, 2, 0, 0, 0);",
                params![&local_rid[..], &pk_new[..]],
            )?;
            tx.execute(
                "INSERT INTO local_radio_state (radio_id, pairing_state, ble_pin, last_connected_ms, last_contact_sync_secs)
                 VALUES (?1, 'paired', 0, 1700000999000, 0);",
                params![&local_rid[..]],
            )?;
            tx.execute(
                "INSERT INTO radio_key_aliases (public_key, radio_id, recorded_at_ms) VALUES (?1, ?2, 1700000500000);",
                params![&pk_old[..], &local_rid[..]],
            )?;
            Ok(())
        }).unwrap();

        let staged_alias = stage_backup_reader_with_limits(
            Cursor::new(deflate_json(&v2_env)),
            tmp.path(),
            &cancel,
            BackupLimits::default(),
        )
        .unwrap();
        commit_staged_backup(&rotated, staged_alias, 1_750_000_020, None, &cancel).unwrap();
        rotated.with_read(|conn| {
            let radio_cnt: i64 = conn.query_row("SELECT COUNT(*) FROM radios;", [], |r| r.get(0))?;
            assert_eq!(radio_cnt, 1, "rotated radio alias reconciles pre-rotation backup into local radio_id");
            let remapped_room = derive_room_membership_id(&local_rid, &room_pk);
            let cursor_secs: i64 = conn.query_row(
                "SELECT last_sync_timestamp_secs FROM local_room_sync_cursors WHERE room_membership_id = ?1;",
                [&remapped_room[..]],
                |r| r.get(0),
            )?;
            assert_eq!(cursor_secs, 77_777);
            Ok(())
        })
        .unwrap();
    }
}
