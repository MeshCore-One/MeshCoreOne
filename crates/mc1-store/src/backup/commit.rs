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
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::codec::uuid_v5::{ms_to_unix_secs_floor, outgoing_message_dedup_key};
use crate::db::{
    SqliteStore,
    schema_indexes::{MESSAGES_FTS_TRIGGERS_DDL, ROOM_MESSAGES_FTS_TRIGGERS_DDL},
};
use crate::error::{BackupError, StorageError};
use crate::store::{
    channels::CHANNEL_STAGE_COLS,
    contacts::CONTACT_STAGE_COLS,
    devices::{insert_radio_endpoints_with_updated_at_tx, insert_radio_regions_with_updated_at_tx},
    diagnostics::SNAPSHOT_SELECT_COLS,
    discovered_nodes::{DISCOVERED_NODE_SELECT_COLS, MAX_DISCOVERED_NODES},
    messages::{
        MESSAGE_DIRECTION_INCOMING, MESSAGE_DIRECTION_OUTGOING, MESSAGE_INSERT_COLS,
        MESSAGE_REPEAT_SELECT_COLS,
    },
    reactions::REACTION_SELECT_COLS,
    rooms::{
        REMOTE_ADMIN_TARGET_STAGE_COLS, ROOM_MEMBERSHIP_STAGE_COLS, ROOM_MESSAGE_INSERT_COLS,
        ROOM_MESSAGE_REPLAY_SQL,
    },
    sync_meta::{sha256_bytes, upsert_media_blob_tx},
};
use crate::{
    BackupDeviceCandidate, FloodScope, RadioIdMappingPlan, build_radio_id_mapping, remap_radio_id,
};
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport,
    classify_channel_datagram_for_transport, datagram_match_window,
};
use mc1_codecs::reactions::{ReactionSummaryEntry, format_reaction_summary_entries};
use mc1_codecs::{
    PublicKey, RadioId, channel_datagram_dedup_key, channel_text_dedup_key,
    direct_message_dedup_key, format_uuid_upper, zc_vcontact_public_key,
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

fn main_opt_blob_16(row: &Row<'_>, idx: usize) -> Result<Option<UuidBytes>, BackupError> {
    Ok(crate::db::opt_blob_uuid(row, idx)?)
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

enum OwnedIdResolution {
    SameOwner,
    Use(UuidBytes),
}

struct IdResolver<'tx> {
    exists: rusqlite::Statement<'tx>,
    owner: Option<rusqlite::Statement<'tx>>,
}

impl<'tx> IdResolver<'tx> {
    fn new(tx: &'tx Transaction<'_>, table: &str) -> Result<Self, BackupError> {
        let sql = format!("SELECT EXISTS(SELECT 1 FROM main.{table} WHERE id = ?1);");
        Ok(Self {
            exists: tx.prepare(&sql)?,
            owner: None,
        })
    }

    fn with_owner(
        tx: &'tx Transaction<'_>,
        table: &str,
        owner_col: &str,
    ) -> Result<Self, BackupError> {
        let exists_sql = format!("SELECT EXISTS(SELECT 1 FROM main.{table} WHERE id = ?1);");
        let owner_sql = format!("SELECT {owner_col} FROM main.{table} WHERE id = ?1;");
        Ok(Self {
            exists: tx.prepare(&exists_sql)?,
            owner: Some(tx.prepare(&owner_sql)?),
        })
    }

    fn fresh(&mut self, mut candidate: UuidBytes) -> Result<UuidBytes, BackupError> {
        while self
            .exists
            .query_row([&candidate[..]], |r| r.get::<_, bool>(0))?
        {
            candidate = new_uuid_v4()?;
        }
        Ok(candidate)
    }

    fn remint(&mut self) -> Result<UuidBytes, BackupError> {
        self.fresh(new_uuid_v4()?)
    }

    fn owner(&mut self, id: &UuidBytes) -> Result<Option<UuidBytes>, BackupError> {
        let stmt = self.owner.as_mut().ok_or(BackupError::CorruptedManifest)?;
        Ok(stmt
            .query_row([&id[..]], |r| crate::db::blob_uuid(r, 0))
            .optional()?)
    }

    fn opt_owner(&mut self, id: &UuidBytes) -> Result<OptOwnerLookup, BackupError> {
        let stmt = self.owner.as_mut().ok_or(BackupError::CorruptedManifest)?;
        Ok(
            match stmt
                .query_row([&id[..]], |r| crate::db::opt_blob_uuid(r, 0))
                .optional()?
            {
                Some(existing) => OptOwnerLookup::Present(existing),
                None => OptOwnerLookup::Missing,
            },
        )
    }

    fn resolve_owned(
        &mut self,
        id: UuidBytes,
        expected_owner: UuidBytes,
    ) -> Result<OwnedIdResolution, BackupError> {
        match self.owner(&id)? {
            Some(existing) if existing == expected_owner => Ok(OwnedIdResolution::SameOwner),
            Some(_) => Ok(OwnedIdResolution::Use(self.remint()?)),
            None => Ok(OwnedIdResolution::Use(id)),
        }
    }

    fn resolve_opt_owned(
        &mut self,
        id: UuidBytes,
        expected_owner: Option<UuidBytes>,
    ) -> Result<OwnedIdResolution, BackupError> {
        match self.opt_owner(&id)? {
            OptOwnerLookup::Present(existing) if existing == expected_owner => {
                Ok(OwnedIdResolution::SameOwner)
            }
            OptOwnerLookup::Present(_) => Ok(OwnedIdResolution::Use(self.remint()?)),
            OptOwnerLookup::Missing => Ok(OwnedIdResolution::Use(id)),
        }
    }
}

enum OptOwnerLookup {
    Missing,
    Present(Option<UuidBytes>),
}

fn remap_dm_contact(cid: &mut Option<UuidBytes>, contact_id_map: &HashMap<UuidBytes, UuidBytes>) {
    if let Some(old_c) = *cid
        && let Some(&new_c) = contact_id_map.get(&old_c)
    {
        *cid = Some(new_c);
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
    let (radio_plan, _max_ch_by_radio, valid_radios) = commit_devices(tx, cancel, &mut result)?;
    let mut ctx = CommitCtx {
        radio_map: &radio_plan.mapping,
        valid_radios: &valid_radios,
        seen_radios: BTreeSet::new(),
        cancel,
        result,
    };

    let contacts = commit_contacts_and_avatars(tx, &mut ctx, now_unix)?;
    let ch_res = commit_channels_and_dropped(tx, &mut ctx)?;
    let room_memberships = commit_room_memberships(tx, &mut ctx)?;
    commit_remote_admin_targets(tx, &mut ctx)?;
    let msg_out = commit_messages(
        tx,
        &mut ctx,
        &contacts.id_map,
        &contacts.valid_ids,
        &contacts.meta_by_id,
        &ch_res,
    )?;
    commit_repeats_and_reactions(
        tx,
        &mut ctx,
        &contacts.id_map,
        &contacts.valid_ids,
        &ch_res,
        &msg_out,
    )?;
    let room_max_dates = commit_room_messages(
        tx,
        &mut ctx,
        &room_memberships.id_map,
        &room_memberships.all_ids,
        &room_memberships.meta_by_id,
    )?;
    commit_saved_trace_paths(tx, &mut ctx)?;
    commit_blocked_senders(tx, &mut ctx)?;
    commit_node_snapshots(tx, &mut ctx)?;
    commit_discovered_nodes(tx, &mut ctx)?;
    reconcile_last_message_dates(
        tx,
        &msg_out.contact_max_dates,
        &msg_out.channel_max_dates,
        &room_max_dates,
    )?;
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

    let (mut local_by_pk, mut local_radios, mut max_ch_by_radio) =
        (BTreeMap::new(), BTreeSet::new(), HashMap::new());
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

    let plan = build_radio_id_mapping(&candidates, &local_by_pk, &local_radios)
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
             advert_location_policy, ocv_preset, applied_radio_preset_id, custom_ocv_array_string
         )
         SELECT ?1, public_key, node_name, firmware_version, firmware_version_string,
                manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth,
                spreading_factor, coding_rate, tx_power, max_tx_power, 0.0, 0.0,
                client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency,
                pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate,
                manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks,
                telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env,
                advert_location_policy, ocv_preset, applied_radio_preset_id, custom_ocv_array_string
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
             custom_ocv_array_string = COALESCE(main.radios.custom_ocv_array_string, s.custom_ocv_array_string)
         FROM staging.devices s
         WHERE main.radios.radio_id = ?1 AND s.rowid = ?2 AND (
             (main.radios.ocv_preset IS NULL AND s.ocv_preset IS NOT NULL)
             OR (main.radios.custom_ocv_array_string IS NULL AND s.custom_ocv_array_string IS NOT NULL)
         );",
    )?;
    let mut merged_matched_radios = HashSet::new();
    for (idx, dev) in staging_rows.iter().enumerate() {
        if unmatched_set.contains(&idx) || !local_by_pk.contains_key(&PublicKey(dev.pk)) {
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

#[derive(Debug, Clone, Copy, Default)]
struct LocalReadWatermark {
    sort_date_ms: Option<i64>,
    message_id: Option<UuidBytes>,
}

impl LocalReadWatermark {
    fn is_row_unread(self, row_sort_ms: i64, row_id: UuidBytes) -> bool {
        match (self.sort_date_ms, self.message_id) {
            (None, _) => true,
            (Some(ws), Some(wid)) => row_sort_ms > ws || (row_sort_ms == ws && row_id > wid),
            (Some(ws), None) => row_sort_ms > ws,
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
struct StagedConversationMeta {
    existed_locally: bool,
    pre_local_watermark: LocalReadWatermark,
    staged_unread_count: i64,
    staged_unread_mention_count: i64,
}

struct StagedIncomingTrack {
    target_id: UuidBytes,
    newly_inserted: bool,
    staged_is_read: Option<bool>,
}

struct MainConversationRow {
    id: UuidBytes,
    sort_date_ms: i64,
    is_incoming: bool,
    contains_self_mention: bool,
    mention_seen: bool,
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

#[allow(clippy::type_complexity)]
fn plan_conversation_resequence(
    meta: StagedConversationMeta,
    has_staged_header: bool,
    all_rows: &[MainConversationRow],
    newly_inserted_ids: &HashSet<UuidBytes>,
    staged_in: &[StagedIncomingTrack],
    next_seq: &mut i64,
) -> (
    Vec<(UuidBytes, i64)>,
    Vec<(UuidBytes, i64)>,
    LocalReadWatermark,
    i64,
    i64,
) {
    let clamped_staged_unread = meta.staged_unread_count.max(0);
    let target_staged_unread = usize::try_from(clamped_staged_unread).unwrap_or(usize::MAX);
    let mut staged_unread_ids = HashSet::new();
    if has_staged_header {
        if target_staged_unread > 0 {
            let has_v1_v2_flags = staged_in.iter().any(|s| s.staged_is_read.is_some());
            let flagged_unread = staged_in
                .iter()
                .filter(|s| s.staged_is_read == Some(false))
                .count();
            if has_v1_v2_flags && flagged_unread == target_staged_unread {
                for s in staged_in {
                    if s.newly_inserted && s.staged_is_read == Some(false) {
                        staged_unread_ids.insert(s.target_id);
                    }
                }
            } else {
                let tail = target_staged_unread.min(staged_in.len());
                for s in &staged_in[staged_in.len() - tail..] {
                    if s.newly_inserted {
                        staged_unread_ids.insert(s.target_id);
                    }
                }
            }
        }
    } else {
        for s in staged_in {
            if s.newly_inserted && s.staged_is_read == Some(false) {
                staged_unread_ids.insert(s.target_id);
            }
        }
    }

    let mut is_unread = vec![false; all_rows.len()];
    let mut has_pre_existing_local = false;
    for (i, r) in all_rows.iter().enumerate() {
        let is_new = newly_inserted_ids.contains(&r.id);
        if !is_new {
            has_pre_existing_local = true;
        }
        if !r.is_incoming {
            continue;
        }
        is_unread[i] = if is_new {
            staged_unread_ids.contains(&r.id)
        } else {
            meta.pre_local_watermark.is_row_unread(r.sort_date_ms, r.id)
        };
    }

    let first_unread = is_unread.iter().position(|&flag| flag);
    let contiguous = first_unread.is_none_or(|fu| {
        !all_rows
            .iter()
            .enumerate()
            .any(|(i, r)| i > fu && r.is_incoming && !is_unread[i])
    });

    let mut updates = Vec::new();
    let new_watermark = if meta.existed_locally || !contiguous {
        updates.reserve(all_rows.len());
        let mut last_read_idx = None;
        for (i, r) in all_rows.iter().enumerate() {
            if !is_unread[i] {
                *next_seq += 1;
                updates.push((r.id, *next_seq));
                last_read_idx = Some(i);
            }
        }
        for (i, r) in all_rows.iter().enumerate() {
            if is_unread[i] {
                *next_seq += 1;
                updates.push((r.id, *next_seq));
            }
        }
        match last_read_idx {
            Some(idx) => LocalReadWatermark {
                sort_date_ms: Some(all_rows[idx].sort_date_ms),
                message_id: Some(all_rows[idx].id),
            },
            None => meta.pre_local_watermark,
        }
    } else {
        match first_unread {
            None if clamped_staged_unread == 0 => {
                all_rows
                    .last()
                    .map_or_else(LocalReadWatermark::default, |r| LocalReadWatermark {
                        sort_date_ms: Some(r.sort_date_ms),
                        message_id: Some(r.id),
                    })
            }
            None | Some(0) => LocalReadWatermark::default(),
            Some(fu) => LocalReadWatermark {
                sort_date_ms: Some(all_rows[fu - 1].sort_date_ms),
                message_id: Some(all_rows[fu - 1].id),
            },
        }
    };

    let mut sort_bumps = Vec::new();
    if let Some(wm_ms) = new_watermark.sort_date_ms {
        let bumped_ms = wm_ms.saturating_add(1);
        for (i, r) in all_rows.iter().enumerate() {
            if is_unread[i]
                && r.sort_date_ms.div_euclid(1_000) == wm_ms.div_euclid(1_000)
                && r.sort_date_ms <= wm_ms
            {
                sort_bumps.push((r.id, bumped_ms));
            }
        }
    }

    let derived_unread = is_unread.iter().filter(|&&flag| flag).count() as i64;
    let derived_mentions = all_rows
        .iter()
        .enumerate()
        .filter(|&(i, r)| is_unread[i] && r.contains_self_mention && !r.mention_seen)
        .count() as i64;
    let (final_unread, final_mention) =
        if has_pre_existing_local || target_staged_unread <= staged_in.len() {
            (derived_unread, derived_mentions)
        } else {
            (
                clamped_staged_unread.max(derived_unread),
                meta.staged_unread_mention_count
                    .max(0)
                    .max(derived_mentions),
            )
        };
    (
        updates,
        sort_bumps,
        new_watermark,
        final_unread,
        final_mention,
    )
}

struct CommittedRoomMemberships {
    id_map: HashMap<UuidBytes, UuidBytes>,
    all_ids: HashSet<UuidBytes>,
    meta_by_id: HashMap<UuidBytes, StagedConversationMeta>,
}

struct CommittedContacts {
    id_map: HashMap<UuidBytes, UuidBytes>,
    valid_ids: HashSet<UuidBytes>,
    meta_by_id: HashMap<UuidBytes, StagedConversationMeta>,
}

fn commit_room_memberships(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<CommittedRoomMemberships, BackupError> {
    let ins_sql = format!(
        "INSERT INTO main.room_memberships ({ROOM_MEMBERSHIP_STAGE_COLS})
         SELECT ?3, ?2, public_key, name, latitude, longitude, permission_level_raw_value, last_connected_ms, unread_count, notification_level, is_pinned, last_message_date_ms
         FROM staging.room_memberships WHERE rowid = ?1
         ON CONFLICT(radio_id, public_key) DO NOTHING;"
    );
    let mut ins = tx.prepare(&ins_sql)?;
    let mut ids = IdResolver::new(tx, "room_memberships")?;
    let mut find_id = tx.prepare(
        "SELECT id, last_read_sort_date_ms, last_read_message_id FROM main.room_memberships WHERE radio_id = ?1 AND public_key = ?2;",
    )?;
    let mut upd = tx.prepare(
        "UPDATE main.room_memberships SET
             unread_count = MAX(main.room_memberships.unread_count, s.unread_count),
             notification_level = CASE WHEN main.room_memberships.notification_level = 2 AND s.notification_level != 2 THEN s.notification_level ELSE main.room_memberships.notification_level END,
             is_pinned = CASE WHEN s.is_pinned != 0 THEN 1 ELSE main.room_memberships.is_pinned END,
             permission_level_raw_value = MAX(main.room_memberships.permission_level_raw_value, s.permission_level_raw_value),
             last_connected_ms = CASE WHEN s.last_connected_ms IS NOT NULL AND (main.room_memberships.last_connected_ms IS NULL OR main.room_memberships.last_connected_ms < s.last_connected_ms) THEN s.last_connected_ms ELSE main.room_memberships.last_connected_ms END,
             last_message_date_ms = CASE WHEN s.last_message_date_ms IS NOT NULL AND (main.room_memberships.last_message_date_ms IS NULL OR main.room_memberships.last_message_date_ms < s.last_message_date_ms) THEN s.last_message_date_ms ELSE main.room_memberships.last_message_date_ms END
         FROM staging.room_memberships s
         WHERE main.room_memberships.id = ?1 AND s.rowid = ?2 AND (
             main.room_memberships.unread_count < s.unread_count
             OR (main.room_memberships.notification_level = 2 AND s.notification_level != 2)
             OR (main.room_memberships.is_pinned = 0 AND s.is_pinned != 0)
             OR main.room_memberships.permission_level_raw_value < s.permission_level_raw_value
             OR (s.last_connected_ms IS NOT NULL AND (main.room_memberships.last_connected_ms IS NULL OR main.room_memberships.last_connected_ms < s.last_connected_ms))
             OR (s.last_message_date_ms IS NOT NULL AND (main.room_memberships.last_message_date_ms IS NULL OR main.room_memberships.last_message_date_ms < s.last_message_date_ms))
         );",
    )?;

    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    let (mut id_map, mut all_ids, mut meta_by_id) =
        (HashMap::new(), HashSet::new(), HashMap::new());
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, public_key, unread_count FROM staging.room_memberships ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, bid, pk, b_unread): (i64, UuidBytes, Vec<u8>, i64) =
                (r.get(0)?, staged_blob_16(r, 1)?, r.get(3)?, r.get(4)?);
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 2)?) else {
                skipped += 1;
                return Ok(());
            };
            let target_id = ids.fresh(bid)?;
            if ins.execute(params![rowid, &rid[..], &target_id[..]])? > 0 {
                all_ids.insert(target_id);
                meta_by_id.insert(
                    target_id,
                    StagedConversationMeta {
                        existed_locally: false,
                        pre_local_watermark: LocalReadWatermark::default(),
                        staged_unread_count: b_unread.max(0),
                        staged_unread_mention_count: 0,
                    },
                );
                if target_id != bid {
                    id_map.insert(bid, target_id);
                }
                inserted += 1;
                return Ok(());
            }
            let (loc_id, pre_wm) = find_id.query_row(params![&rid[..], &pk], |x| {
                Ok((
                    crate::db::blob_uuid(x, 0)?,
                    LocalReadWatermark {
                        sort_date_ms: x.get(1)?,
                        message_id: crate::db::opt_blob_uuid(x, 2)?,
                    },
                ))
            })?;
            meta_by_id
                .entry(loc_id)
                .and_modify(|m| {
                    m.staged_unread_count = m.staged_unread_count.max(b_unread.max(0));
                })
                .or_insert(StagedConversationMeta {
                    existed_locally: true,
                    pre_local_watermark: pre_wm,
                    staged_unread_count: b_unread.max(0),
                    staged_unread_mention_count: 0,
                });
            if upd.execute(params![&loc_id[..], rowid])? > 0 {
                merged += 1;
            } else {
                skipped += 1;
            }
            all_ids.insert(loc_id);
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
        meta_by_id,
    })
}

fn commit_remote_admin_targets(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    let ins_sql = format!(
        "INSERT INTO main.remote_admin_targets ({REMOTE_ADMIN_TARGET_STAGE_COLS})
         SELECT ?3, ?2, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_ms
         FROM staging.remote_admin_targets WHERE rowid = ?1
         ON CONFLICT(radio_id, public_key) DO NOTHING;"
    );
    let mut ins = tx.prepare(&ins_sql)?;
    let mut ids = IdResolver::new(tx, "remote_admin_targets")?;
    let mut find_id = tx.prepare(
        "SELECT id FROM main.remote_admin_targets WHERE radio_id = ?1 AND public_key = ?2;",
    )?;
    let mut upd = tx.prepare(
        "UPDATE main.remote_admin_targets SET
             permission_level_raw_value = MAX(main.remote_admin_targets.permission_level_raw_value, s.permission_level_raw_value),
             last_connected_ms = CASE WHEN s.last_connected_ms IS NOT NULL AND (main.remote_admin_targets.last_connected_ms IS NULL OR main.remote_admin_targets.last_connected_ms < s.last_connected_ms) THEN s.last_connected_ms ELSE main.remote_admin_targets.last_connected_ms END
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
            let (rowid, bid, pk): (i64, UuidBytes, Vec<u8>) =
                (r.get(0)?, staged_blob_16(r, 1)?, r.get(3)?);
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 2)?) else {
                skipped += 1;
                return Ok(());
            };
            let target_id = ids.fresh(bid)?;
            if ins.execute(params![rowid, &rid[..], &target_id[..]])? > 0 {
                inserted += 1;
                return Ok(());
            }
            let loc_id =
                find_id.query_row(params![&rid[..], &pk], |x| crate::db::blob_uuid(x, 0))?;
            if upd.execute(params![&loc_id[..], rowid])? > 0 {
                merged += 1;
            } else {
                skipped += 1;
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
    let ins_sql = format!(
        "INSERT INTO main.contacts ({CONTACT_STAGE_COLS})
         SELECT ?6, ?2, public_key, name, type_raw_value, ?3, out_path_length, out_path, last_advert_timestamp, latitude, longitude, rf_last_modified_secs, ?4, nickname, is_blocked, is_muted, is_pinned, last_message_date_ms, unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, ?5, my_node_firmware_version
         FROM staging.contacts WHERE rowid = ?1
         ON CONFLICT(radio_id, public_key) DO NOTHING;"
    );
    let mut ins = tx.prepare(&ins_sql)?;
    let mut ids = IdResolver::new(tx, "contacts")?;
    let mut find_id = tx.prepare(
        "SELECT id, last_read_sort_date_ms, last_read_message_id FROM main.contacts WHERE radio_id = ?1 AND public_key = ?2;",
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
             last_heard_timestamp = MAX(main.contacts.last_heard_timestamp, ?3)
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
         );",
    )?;
    let mut sel_avatar =
        tx.prepare("SELECT avatar_image_data FROM staging.contacts WHERE rowid = ?1;")?;
    let mut ins_avatar = tx.prepare(
        "INSERT OR IGNORE INTO main.contact_avatars (public_key, image_sha256, updated_at_ms, image_data)
         VALUES (?1, ?2, ?3, ?4);",
    )?;

    let cli_mask = i64::from(ContactFlags::REMOTE_CLI_ALLOWED.0);
    let fav_bit = i64::from(ContactFlags::FAVORITE.0);
    let upper_heard = now_unix.saturating_add(LAST_HEARD_CLAMP_WINDOW_SECONDS);
    let now_ms = i64::from(now_unix) * 1_000;
    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    let (mut contact_id_map, mut contact_meta) = (HashMap::new(), HashMap::new());
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, public_key, flags, last_heard_timestamp, is_my_node, is_favorite, unread_count, unread_mention_count FROM staging.contacts ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, bid, pk): (i64, UuidBytes, Vec<u8>) =
                (r.get(0)?, staged_blob_16(r, 1)?, r.get(3)?);
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 2)?) else {
                skipped += 1;
                return Ok(());
            };
            let (b_flags, b_heard, b_is_my_node, b_is_favorite, b_unread, b_mention): (
                i64,
                u32,
                bool,
                bool,
                i64,
                i64,
            ) = (
                r.get(4)?,
                r.get::<_, Option<i64>>(5)?
                    .map_or(0u32, |v| clamp_u32(v).min(upper_heard)),
                r.get(6)?,
                r.get(7)?,
                r.get(8)?,
                r.get(9)?,
            );
            let merged_flags = (b_flags | if b_is_favorite { fav_bit } else { 0 }) & !cli_mask;
            let is_v = v_keys
                .get(&rid)
                .is_some_and(|vk| vk.as_slice() == pk.as_slice());
            let mut try_insert_avatar = || -> Result<bool, BackupError> {
                if pk.len() == 32
                    && let Some(&win_rowid) = avatar_winners.get(&pk)
                    && let Some(img_bytes) = sel_avatar
                        .query_row([win_rowid], |x| x.get::<_, Option<Vec<u8>>>(0))
                        .optional()?
                        .flatten()
                    && !img_bytes.is_empty()
                {
                    let sha = sha256_bytes(&img_bytes);
                    return Ok(ins_avatar.execute(params![
                        pk.as_slice(),
                        &sha[..],
                        now_ms,
                        &img_bytes
                    ])? > 0);
                }
                Ok(false)
            };
            let target_id = ids.fresh(bid)?;
            if ins.execute(params![
                rowid,
                &rid[..],
                merged_flags,
                i64::from(b_heard),
                !is_v && b_is_my_node,
                &target_id[..],
            ])? > 0
            {
                valid_ids.insert(target_id);
                let _ = try_insert_avatar()?;
                contact_meta.insert(
                    target_id,
                    StagedConversationMeta {
                        existed_locally: false,
                        pre_local_watermark: LocalReadWatermark::default(),
                        staged_unread_count: b_unread.max(0),
                        staged_unread_mention_count: b_mention.max(0),
                    },
                );
                if target_id != bid {
                    contact_id_map.insert(bid, target_id);
                }
                inserted += 1;
                return Ok(());
            }
            let (loc_id, pre_wm) = find_id.query_row(params![&rid[..], &pk], |x| {
                Ok((
                    crate::db::blob_uuid(x, 0)?,
                    LocalReadWatermark {
                        sort_date_ms: x.get(1)?,
                        message_id: crate::db::opt_blob_uuid(x, 2)?,
                    },
                ))
            })?;
            valid_ids.insert(loc_id);
            contact_meta
                .entry(loc_id)
                .and_modify(|m| {
                    m.staged_unread_count = m.staged_unread_count.max(b_unread.max(0));
                    m.staged_unread_mention_count =
                        m.staged_unread_mention_count.max(b_mention.max(0));
                })
                .or_insert(StagedConversationMeta {
                    existed_locally: true,
                    pre_local_watermark: pre_wm,
                    staged_unread_count: b_unread.max(0),
                    staged_unread_mention_count: b_mention.max(0),
                });
            let changed = upd.execute(params![
                &loc_id[..],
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
        meta_by_id: contact_meta,
    })
}

#[derive(Default)]
struct StagedChannelResolution {
    by_staged_id: HashMap<(UuidBytes, UuidBytes), UuidBytes>,
    by_legacy_slot: HashMap<(UuidBytes, u8), UuidBytes>,
    meta_by_id: HashMap<UuidBytes, StagedConversationMeta>,
}

fn commit_channels_and_dropped(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<StagedChannelResolution, BackupError> {
    struct ChMeta {
        id: UuidBytes,
        rid: UuidBytes,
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
    }
    let read_meta = |r: &Row<'_>,
                     id: UuidBytes,
                     rid: UuidBytes,
                     raw_rid: UuidBytes,
                     legacy_idx: Option<u8>|
     -> Result<ChMeta, BackupError> {
        let scope_raw: String = r.get(10)?;
        let flood_scope = FloodScope::from_sql_str(&scope_raw)?;
        Ok(ChMeta {
            id,
            rid,
            raw_rid,
            legacy_idx,
            name: r.get(3)?,
            secret: r.get(4)?,
            last_msg_ms: r.get(5)?,
            unread: r.get(6)?,
            mention: r.get(7)?,
            notif: r.get(8)?,
            pinned: r.get(9)?,
            flood_scope,
        })
    };

    let (mut staged, mut staged_radios) = (Vec::new(), HashSet::new());
    let mut skipped_orphan_radios = 0usize;
    for_each_row(
        tx,
        "SELECT rowid, radio_id, id, name, secret, last_message_date_ms, unread_count, unread_mention_count, notification_level, is_pinned, flood_scope, legacy_channel_index FROM staging.channels ORDER BY rowid ASC;",
        [],
        |r| {
            let raw_rid = staged_blob_16(r, 1)?;
            let Some(rid) = ctx.resolve_radio(raw_rid) else {
                skipped_orphan_radios += 1;
                return Ok(());
            };
            staged_radios.insert(rid);
            let staged_id = staged_blob_16(r, 2)?;
            let legacy_idx = r.get::<_, Option<i64>>(11)?.map(|v| v as u8);
            staged.push((
                r.get::<_, i64>(0)?,
                read_meta(r, staged_id, rid, raw_rid, legacy_idx)?,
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

    let (mut by_secret, mut locals, mut used_ids, mut pre_existing_wm) =
        (HashMap::new(), Vec::new(), HashSet::new(), HashMap::new());
    for_each_row(
        tx,
        "SELECT id, radio_id, id, name, canonical_secret, last_message_date_ms, unread_count, unread_mention_count, notification_level, is_pinned, flood_scope, last_read_sort_date_ms, last_read_message_id FROM main.channels;",
        [],
        |r| {
            let id = main_blob_16(r, 0)?;
            used_ids.insert(id);
            let rid = main_blob_16(r, 1)?;
            if !staged_radios.contains(&rid) {
                return Ok(());
            }
            let wm = LocalReadWatermark {
                sort_date_ms: r.get(11)?,
                message_id: main_opt_blob_16(r, 12)?,
            };
            pre_existing_wm.insert(id, wm);
            let c = read_meta(r, id, rid, rid, None)?;
            let pos = locals.len();
            by_secret.insert((rid, canonical_channel_secret(&c.secret).to_vec()), pos);
            locals.push(c);
            Ok(())
        },
    )?;

    let mut upd = tx.prepare("UPDATE main.channels SET last_message_date_ms = ?2, unread_count = ?3, unread_mention_count = ?4, notification_level = ?5, is_pinned = ?6, flood_scope = ?7 WHERE id = ?1;")?;
    let ins_sql = format!(
        "INSERT INTO main.channels ({CHANNEL_STAGE_COLS}) SELECT ?1, ?2, name, ?4, ?4, ?5, last_message_date_ms, unread_count, unread_mention_count, notification_level, is_pinned, flood_scope FROM staging.channels WHERE rowid = ?3;"
    );
    let mut ins = tx.prepare(&ins_sql)?;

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
                ])?;
                merged += 1;
            } else {
                skipped += 1;
            }
            res.meta_by_id
                .entry(loc.id)
                .and_modify(|m| {
                    m.staged_unread_count = m.staged_unread_count.max(c.unread.max(0));
                    m.staged_unread_mention_count =
                        m.staged_unread_mention_count.max(c.mention.max(0));
                })
                .or_insert_with(|| {
                    let existed_locally = pre_existing_wm.contains_key(&loc.id);
                    StagedConversationMeta {
                        existed_locally,
                        pre_local_watermark: pre_existing_wm
                            .get(&loc.id)
                            .copied()
                            .unwrap_or_default(),
                        staged_unread_count: c.unread.max(0),
                        staged_unread_mention_count: c.mention.max(0),
                    }
                });
            res.by_staged_id.insert((c.raw_rid, staged_id), loc.id);
            if let Some(idx) = c.legacy_idx {
                res.by_legacy_slot.insert((c.raw_rid, idx), loc.id);
            }
            continue;
        }
        let target_id = if used_ids.insert(staged_id) {
            staged_id
        } else {
            loop {
                let fresh = new_uuid_v4()?;
                if used_ids.insert(fresh) {
                    break fresh;
                }
            }
        };
        ins.execute(params![
            &target_id[..],
            &c.rid[..],
            rowid,
            norm_secret.as_slice(),
            kind.as_sql_str()
        ])?;
        let pos = locals.len();
        by_secret.insert((c.rid, norm_secret.clone()), pos);
        res.meta_by_id.insert(
            target_id,
            StagedConversationMeta {
                existed_locally: false,
                pre_local_watermark: LocalReadWatermark::default(),
                staged_unread_count: c.unread.max(0),
                staged_unread_mention_count: c.mention.max(0),
            },
        );
        res.by_staged_id.insert((c.raw_rid, staged_id), target_id);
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

struct SkippedIncomingPath {
    local_id: UuidBytes,
    created_at_ms: i64,
    path_nodes: Option<Vec<u8>>,
    path_length: i64,
    snr: Option<f64>,
    rssi: Option<i64>,
}

struct LiftedReactionCarrier {
    id: UuidBytes,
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
    contact_meta: &HashMap<UuidBytes, StagedConversationMeta>,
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
    let mut staged_incoming_by_contact: HashMap<UuidBytes, Vec<StagedIncomingTrack>> =
        HashMap::new();
    let mut staged_incoming_by_channel: HashMap<UuidBytes, Vec<StagedIncomingTrack>> =
        HashMap::new();
    let mut newly_inserted_by_contact: BTreeMap<UuidBytes, HashSet<UuidBytes>> = BTreeMap::new();
    let mut newly_inserted_by_channel: BTreeMap<UuidBytes, HashSet<UuidBytes>> = BTreeMap::new();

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

    let mut msg_ids = IdResolver::with_owner(tx, "messages", "radio_id")?;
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
    let ins_sql = format!(
        "INSERT INTO main.messages ({MESSAGE_INSERT_COLS})
         SELECT ?8, ?7, ?2, ?3, ?4, text, timestamp, created_at_ms, sort_date_ms, direction_raw_value, status, text_type_raw_value, ack_code, path_length, snr, rssi, path_nodes, sender_key_prefix, sender_node_name, ?5, round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ?6, link_preview_url, link_preview_title, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary, route_type_raw_value, region_scope, region_scope_matches_json, transport_raw_value, payload_kind, ?9, has_wire_send_time, has_inline_media, searchable_text_override
         FROM staging.messages WHERE rowid = ?1;"
    );
    let mut ins = tx.prepare(&ins_sql)?;

    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, contact_id, channel_id, text, timestamp, created_at_ms, direction_raw_value, path_length, snr, rssi, path_nodes, sender_node_name, sender_timestamp, reaction_target_message_id, reaction_sender_name, reply_to_id, sort_date_ms, status, legacy_channel_index, text_type_raw_value, sender_key_prefix, failure_seen, payload_kind, media_blob, has_wire_send_time, is_read FROM staging.messages ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, id ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, id) = (r.get::<_, i64>(0)?, staged_blob_16(r, 1)?);
            let raw_rid = staged_blob_16(r, 2)?;
            let Some(rid) = ctx.resolve_radio(raw_rid) else {
                skipped += 1;
                return Ok(());
            };
            let mut cid = staged_opt_blob_16(r, 3)?;
            let staged_ch_id = staged_opt_blob_16(r, 4)?;
            let legacy_ch_idx = r.get::<_, Option<i64>>(20)?.map(|v| v as u8);
            let ch_id = if let Some(scid) = staged_ch_id {
                let Some(&mapped) = ch_res.by_staged_id.get(&(raw_rid, scid)) else {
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
            let text: String = r.get(5)?;
            let (ts, created_at_ms, dir) = (
                clamp_u32(r.get(6)?),
                r.get::<_, i64>(7)?,
                r.get::<_, i64>(8)?,
            );
            let (path_len, snr, rssi, path_nodes): (
                i64,
                Option<f64>,
                Option<i64>,
                Option<Vec<u8>>,
            ) = (r.get(9)?, r.get(10)?, r.get(11)?, r.get(12)?);
            let sender: Option<String> = r.get(13)?;
            let sts = r.get::<_, Option<i64>>(14)?.map(clamp_u32);
            let (rx_target, rx_sender, reply_to): (
                Option<UuidBytes>,
                Option<String>,
                Option<UuidBytes>,
            ) = (
                staged_opt_blob_16(r, 15)?,
                r.get(16)?,
                staged_opt_blob_16(r, 17)?,
            );
            let (sort_date_ms, status_raw): (i64, String) = (r.get(18)?, r.get(19)?);
            let status = MessageStatus::from_sql(dir, ch_id.is_some(), &status_raw)
                .map_err(|_| BackupError::InvalidFile)?;
            let text_type = u8::try_from(r.get::<_, i64>(21)?).unwrap_or(0);
            let sender_key_prefix: Option<Vec<u8>> = r.get(22)?;
            let failure_seen: bool = r.get(23)?;
            let payload_kind_raw: String = r.get(24)?;
            let payload_kind = MessagePayloadKind::from_sql_str(&payload_kind_raw)
                .map_err(|_| BackupError::InvalidFile)?;
            let media_blob: Option<Vec<u8>> = r.get(25)?;
            let has_wire_send_time: bool = r.get(26)?;
            let staged_is_read: Option<bool> = r.get(27)?;

            remap_dm_contact(&mut cid, contact_id_map);
            if cid.is_some_and(|c| !valid_contacts.contains(&c)) {
                cid = None;
            }

            if is_legacy_reaction_carrier(rx_target.is_some(), &text, dir, status, ch_id.is_none())
            {
                if let Some(raw_target_message_id) = rx_target {
                    out.lifted_reactions.push(LiftedReactionCarrier {
                        id,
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
                }))
            } else {
                None
            };
            let is_clockless = payload_kind != MessagePayloadKind::Text && !has_wire_send_time;

            let mut track_staged_incoming = |target_id: UuidBytes, newly_inserted: bool| {
                if dir != MESSAGE_DIRECTION_INCOMING {
                    return;
                }
                let entry = StagedIncomingTrack {
                    target_id,
                    newly_inserted,
                    staged_is_read,
                };
                if let Some(c_id) = ch_id {
                    staged_incoming_by_channel
                        .entry(c_id)
                        .or_default()
                        .push(entry);
                } else if let Some(contact_id) = cid {
                    staged_incoming_by_contact
                        .entry(contact_id)
                        .or_default()
                        .push(entry);
                }
            };

            let target_id = if dir == MESSAGE_DIRECTION_OUTGOING {
                match msg_ids.owner(&id)? {
                    Some(owner) if owner == rid => {
                        out.all_message_ids.insert(id);
                        skipped += 1;
                        return Ok(());
                    }
                    Some(_) => {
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
                        let fresh = msg_ids.remint()?;
                        out.message_id_map.insert(id, fresh);
                        fresh
                    }
                    None => id,
                }
            } else {
                let mut skip_incoming = |win: UuidBytes| {
                    track_staged_incoming(win, false);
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
                if dir == MESSAGE_DIRECTION_INCOMING
                    && let (Some(c_id), Some((dt, blob))) = (ch_id, dg.clone())
                {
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
                match msg_ids.resolve_owned(id, rid)? {
                    OwnedIdResolution::SameOwner => {
                        track_staged_incoming(id, false);
                        out.all_message_ids.insert(id);
                        skipped += 1;
                        return Ok(());
                    }
                    OwnedIdResolution::Use(resolved) => {
                        if resolved != id {
                            out.message_id_map.insert(id, resolved);
                        }
                        resolved
                    }
                }
            };

            let effective_dk = if dir == MESSAGE_DIRECTION_OUTGOING {
                if let Some(ref dk) = canonical_dk
                    && !dk_exists_stmt
                        .query_row(params![&rid[..], dk.as_str()], |x| x.get::<_, bool>(0))?
                {
                    dk.clone()
                } else {
                    let conv_id = cid.or(ch_id).unwrap_or(rid);
                    let mut cand = outgoing_message_dedup_key(&conv_id, created_at_ms, &target_id);
                    while dk_exists_stmt
                        .query_row(params![&rid[..], cand.as_str()], |x| x.get::<_, bool>(0))?
                    {
                        let fresh = new_uuid_v4()?;
                        cand = outgoing_message_dedup_key(&conv_id, created_at_ms, &fresh);
                    }
                    cand
                }
            } else {
                let base = incoming_base_dk.expect("incoming dedup key");
                if !dk_exists_stmt
                    .query_row(params![&rid[..], base.as_str()], |x| x.get::<_, bool>(0))?
                {
                    base
                } else {
                    let mut cand = format!("{base}#{}", format_uuid_upper(&target_id));
                    while dk_exists_stmt
                        .query_row(params![&rid[..], cand.as_str()], |x| x.get::<_, bool>(0))?
                    {
                        let fresh = new_uuid_v4()?;
                        cand = format!("{base}#{}", format_uuid_upper(&fresh));
                    }
                    cand
                }
            };

            let media_sha256: Option<[u8; 32]> = if let Some(bytes) = media_blob.as_deref() {
                let media_kind_str = match payload_kind {
                    MessagePayloadKind::MeshSeq => "mesh_seq",
                    MessagePayloadKind::McoImage | MessagePayloadKind::Text => "mco_image",
                };
                Some(upsert_media_blob_tx(
                    tx,
                    media_kind_str,
                    created_at_ms,
                    bytes,
                )?)
            } else {
                None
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
                media_sha256.as_ref().map(|h| &h[..]),
            ])?;
            track_staged_incoming(target_id, true);
            if let Some(c_id) = ch_id {
                newly_inserted_by_channel
                    .entry(c_id)
                    .or_default()
                    .insert(target_id);
            } else if let Some(contact_id) = cid {
                newly_inserted_by_contact
                    .entry(contact_id)
                    .or_default()
                    .insert(target_id);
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

    if !newly_inserted_by_contact.is_empty() || !newly_inserted_by_channel.is_empty() {
        let mut upd_msg_seq =
            tx.prepare("UPDATE main.messages SET admitted_seq = ?2 WHERE id = ?1;")?;
        let mut upd_msg_sort =
            tx.prepare("UPDATE main.messages SET sort_date_ms = ?2 WHERE id = ?1;")?;
        if !newly_inserted_by_contact.is_empty() {
            let mut sel_contact_wm = tx.prepare(
                "SELECT last_read_sort_date_ms, last_read_message_id FROM main.contacts WHERE id = ?1;",
            )?;
            let mut sel_contact_rows = tx.prepare(
                "SELECT id, sort_date_ms, direction_raw_value, contains_self_mention, mention_seen
                 FROM main.messages
                 WHERE contact_id = ?1 AND channel_id IS NULL
                 ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, id ASC;",
            )?;
            let mut upd_contact = tx.prepare(
                "UPDATE main.contacts
                 SET last_read_sort_date_ms = ?2,
                     last_read_message_id = ?3,
                     unread_count = CASE WHEN type_raw_value = 2 THEN 0 ELSE ?4 END,
                     unread_mention_count = CASE WHEN type_raw_value = 2 THEN 0 ELSE ?5 END
                 WHERE id = ?1;",
            )?;
            for (cid, newly_inserted_ids) in &newly_inserted_by_contact {
                ctx.check_cancel()?;
                let (meta, has_header) = match contact_meta.get(cid).copied() {
                    Some(m) => (m, true),
                    None => {
                        let Some(pre_wm) = sel_contact_wm
                            .query_row([&cid[..]], |r| {
                                Ok(LocalReadWatermark {
                                    sort_date_ms: r.get(0)?,
                                    message_id: crate::db::opt_blob_uuid(r, 1)?,
                                })
                            })
                            .optional()?
                        else {
                            continue;
                        };
                        (
                            StagedConversationMeta {
                                existed_locally: true,
                                pre_local_watermark: pre_wm,
                                staged_unread_count: 0,
                                staged_unread_mention_count: 0,
                            },
                            false,
                        )
                    }
                };
                let mut all_rows = Vec::new();
                let mut rows = sel_contact_rows.query([&cid[..]])?;
                while let Some(r) = rows.next()? {
                    all_rows.push(MainConversationRow {
                        id: main_blob_16(r, 0)?,
                        sort_date_ms: r.get(1)?,
                        is_incoming: r.get::<_, i64>(2)? == MESSAGE_DIRECTION_INCOMING,
                        contains_self_mention: r.get(3)?,
                        mention_seen: r.get(4)?,
                    });
                }
                drop(rows);
                let staged_in = staged_incoming_by_contact
                    .get(cid)
                    .map(Vec::as_slice)
                    .unwrap_or(&[]);
                let (updates, sort_bumps, new_wm, final_unread, final_mention) =
                    plan_conversation_resequence(
                        meta,
                        has_header,
                        &all_rows,
                        newly_inserted_ids,
                        staged_in,
                        &mut seq,
                    );
                for (mid, new_seq) in updates {
                    upd_msg_seq.execute(params![&mid[..], new_seq])?;
                }
                for (mid, bumped_ms) in sort_bumps {
                    upd_msg_sort.execute(params![&mid[..], bumped_ms])?;
                    bump_max_date(&mut out.contact_max_dates, *cid, bumped_ms);
                }
                upd_contact.execute(params![
                    &cid[..],
                    new_wm.sort_date_ms,
                    new_wm.message_id.as_ref().map(|b| &b[..]),
                    final_unread,
                    final_mention,
                ])?;
            }
        }
        if !newly_inserted_by_channel.is_empty() {
            let mut sel_ch_wm = tx.prepare(
                "SELECT last_read_sort_date_ms, last_read_message_id FROM main.channels WHERE id = ?1;",
            )?;
            let mut sel_ch_rows = tx.prepare(
                "SELECT id, sort_date_ms, direction_raw_value, contains_self_mention, mention_seen
                 FROM main.messages
                 WHERE channel_id = ?1
                 ORDER BY sort_date_ms ASC, timestamp ASC, created_at_ms ASC, id ASC;",
            )?;
            let mut upd_ch = tx.prepare(
                "UPDATE main.channels
                 SET last_read_sort_date_ms = ?2,
                     last_read_message_id = ?3,
                     unread_count = ?4,
                     unread_mention_count = ?5
                 WHERE id = ?1;",
            )?;
            for (ch_id, newly_inserted_ids) in &newly_inserted_by_channel {
                ctx.check_cancel()?;
                let (meta, has_header) = match ch_res.meta_by_id.get(ch_id).copied() {
                    Some(m) => (m, true),
                    None => {
                        let Some(pre_wm) = sel_ch_wm
                            .query_row([&ch_id[..]], |r| {
                                Ok(LocalReadWatermark {
                                    sort_date_ms: r.get(0)?,
                                    message_id: crate::db::opt_blob_uuid(r, 1)?,
                                })
                            })
                            .optional()?
                        else {
                            continue;
                        };
                        (
                            StagedConversationMeta {
                                existed_locally: true,
                                pre_local_watermark: pre_wm,
                                staged_unread_count: 0,
                                staged_unread_mention_count: 0,
                            },
                            false,
                        )
                    }
                };
                let mut all_rows = Vec::new();
                let mut rows = sel_ch_rows.query([&ch_id[..]])?;
                while let Some(r) = rows.next()? {
                    all_rows.push(MainConversationRow {
                        id: main_blob_16(r, 0)?,
                        sort_date_ms: r.get(1)?,
                        is_incoming: r.get::<_, i64>(2)? == MESSAGE_DIRECTION_INCOMING,
                        contains_self_mention: r.get(3)?,
                        mention_seen: r.get(4)?,
                    });
                }
                drop(rows);
                let staged_in = staged_incoming_by_channel
                    .get(ch_id)
                    .map(Vec::as_slice)
                    .unwrap_or(&[]);
                let (updates, sort_bumps, new_wm, final_unread, final_mention) =
                    plan_conversation_resequence(
                        meta,
                        has_header,
                        &all_rows,
                        newly_inserted_ids,
                        staged_in,
                        &mut seq,
                    );
                for (mid, new_seq) in updates {
                    upd_msg_seq.execute(params![&mid[..], new_seq])?;
                }
                for (mid, bumped_ms) in sort_bumps {
                    upd_msg_sort.execute(params![&mid[..], bumped_ms])?;
                    bump_max_date(&mut out.channel_max_dates, *ch_id, bumped_ms);
                }
                upd_ch.execute(params![
                    &ch_id[..],
                    new_wm.sort_date_ms,
                    new_wm.message_id.as_ref().map(|b| &b[..]),
                    final_unread,
                    final_mention,
                ])?;
            }
        }
    }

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
    rx_ids: &mut IdResolver<'_>,
    id: UuidBytes,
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
                "UPDATE main.reactions SET status_raw_value = ?2, failure_seen = ?3 WHERE id = ?1;",
                params![&existing_id[..], coerced_status.as_i64(), next_failure_seen],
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

    match rx_ids.resolve_owned(id, mid)? {
        OwnedIdResolution::SameOwner => {
            let existing: Option<(i64, bool)> = tx
                .query_row(
                    "SELECT status_raw_value, failure_seen FROM main.reactions WHERE id = ?1 LIMIT 1;",
                    [&id[..]],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            let Some((existing_raw, existing_failure_seen)) = existing else {
                return Ok(ReactionUpsertOutcome::Skipped);
            };
            let existing_status = ReactionStatus::from_sql_i64(existing_raw)?;
            promote_existing(
                id,
                existing_status,
                existing_failure_seen,
                incoming_status,
                incoming_failure_seen,
            )
        }
        OwnedIdResolution::Use(target_id) => {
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
            let (final_status, final_failure_seen) =
                if incoming_status == ReactionStatus::OutgoingPending {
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
    }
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
    let mut rx_ids = IdResolver::with_owner(tx, "reactions", "message_id")?;
    let radio_names = load_radio_node_names(tx)?;

    let sel_rx_sql = format!(
        "SELECT {REACTION_SELECT_COLS}, legacy_channel_index FROM staging.reactions ORDER BY rowid ASC;"
    );
    for_each_row(tx, &sel_rx_sql, [], |r| {
        ctx.check_cancel()?;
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
        let id = staged_blob_16(r, 0)?;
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
            &mut rx_ids,
            id,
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
            &mut rx_ids,
            carrier.id,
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

fn reconcile_last_message_dates(
    tx: &Transaction<'_>,
    contact_max_dates: &HashMap<UuidBytes, i64>,
    channel_max_dates: &HashMap<UuidBytes, i64>,
    room_max_dates: &HashMap<UuidBytes, i64>,
) -> Result<(), BackupError> {
    if !contact_max_dates.is_empty() {
        let mut upd = tx.prepare("UPDATE main.contacts SET last_message_date_ms = ?2 WHERE id = ?1 AND (last_message_date_ms IS NULL OR last_message_date_ms < ?2);")?;
        for (cid, dt) in contact_max_dates {
            upd.execute(params![&cid[..], dt])?;
        }
    }
    if !channel_max_dates.is_empty() {
        let mut upd = tx.prepare("UPDATE main.channels SET last_message_date_ms = ?2 WHERE id = ?1 AND (last_message_date_ms IS NULL OR last_message_date_ms < ?2);")?;
        for (ch_id, dt) in channel_max_dates {
            upd.execute(params![&ch_id[..], dt])?;
        }
    }
    if !room_max_dates.is_empty() {
        let mut upd = tx.prepare("UPDATE main.room_memberships SET last_message_date_ms = ?2 WHERE id = ?1 AND (last_message_date_ms IS NULL OR last_message_date_ms < ?2);")?;
        for (sid, dt) in room_max_dates {
            upd.execute(params![&sid[..], dt])?;
        }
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
            let rid = new_uuid_v4()?;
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
    let mut rep_ids = IdResolver::with_owner(tx, "message_repeats", "message_id")?;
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
        let needs_remint = match rep_ids.owner(&id)? {
            Some(owner_mid) if owner_mid == mid => {
                rep_skip += 1;
                return Ok(());
            }
            Some(_) => {
                if exists_matching_repeat.query_row(
                    params![&mid[..], received_at_ms, &path_nodes, path_len],
                    |x| x.get::<_, bool>(0),
                )? {
                    rep_skip += 1;
                    return Ok(());
                }
                true
            }
            None => false,
        };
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
        let target_rep_id = if needs_remint { rep_ids.remint()? } else { id };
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

fn commit_room_messages(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    membership_id_map: &HashMap<UuidBytes, UuidBytes>,
    all_membership_ids: &HashSet<UuidBytes>,
    membership_meta: &HashMap<UuidBytes, StagedConversationMeta>,
) -> Result<HashMap<UuidBytes, i64>, BackupError> {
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

    let mut replay_stmt = tx.prepare(ROOM_MESSAGE_REPLAY_SQL)?;
    let mut rm_dk_exists = tx.prepare(
        "SELECT EXISTS(SELECT 1 FROM main.room_messages WHERE room_membership_id = ?1 AND deduplication_key = ?2);",
    )?;
    let mut rm_ids = IdResolver::with_owner(tx, "room_messages", "room_membership_id")?;
    let ins_sql = format!(
        "INSERT OR IGNORE INTO main.room_messages ({ROOM_MESSAGE_INSERT_COLS})
         SELECT ?4, ?3, ?2, author_kind, author_key_prefix, author_name, text, timestamp, created_at_ms, ?5, status, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen, has_inline_media, searchable_text_override
         FROM staging.room_messages WHERE rowid = ?1;"
    );
    let mut ins = tx.prepare(&ins_sql)?;

    let (mut inserted, mut skipped) = (0usize, 0usize);
    let mut seq = read_admitted_seq_high_water_tx(tx)?;
    let mut room_max_dates = HashMap::new();
    let mut staged_incoming_by_membership: HashMap<UuidBytes, Vec<StagedIncomingTrack>> =
        HashMap::new();
    let mut newly_inserted_by_membership: BTreeMap<UuidBytes, HashSet<UuidBytes>> = BTreeMap::new();
    for_each_row(
        tx,
        "SELECT rowid, id, room_membership_id, created_at_ms, deduplication_key, timestamp, author_kind, author_key_prefix, text FROM staging.room_messages ORDER BY timestamp ASC, created_at_ms ASC, id ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let rowid: i64 = r.get(0)?;
            let id = staged_blob_16(r, 1)?;
            let mid = remap_id(membership_id_map, staged_blob_16(r, 2)?);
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
                crate::codec::uuid_v5::outgoing_room_message_dedup_key(&mid, created_at_ms, &id)
            } else {
                crate::store::rooms::canonical_remote_room_dedup_key(
                    &mid,
                    ts,
                    author_prefix.as_deref(),
                    &text,
                )
            };
            let mut is_replay = false;
            for probe_dk in if fallback_dk != dedup_key {
                vec![dedup_key.as_str(), fallback_dk.as_str()]
            } else {
                vec![dedup_key.as_str()]
            } {
                let mut rows = replay_stmt.query(params![&mid[..], probe_dk])?;
                while let Some(existing) = rows.next()? {
                    let ex_ts: u32 = existing.get(0)?;
                    let ex_kind: String = existing.get(1)?;
                    let ex_prefix: Option<Vec<u8>> = existing.get(2)?;
                    let ex_text: String = existing.get(3)?;
                    if ex_ts == ts
                        && ex_kind == author_kind
                        && ex_prefix == author_prefix
                        && ex_text.as_bytes() == text.as_bytes()
                    {
                        is_replay = true;
                        break;
                    }
                }
                if is_replay {
                    break;
                }
            }
            if is_replay {
                if !is_from_self {
                    staged_incoming_by_membership.entry(mid).or_default().push(
                        StagedIncomingTrack {
                            target_id: id,
                            newly_inserted: false,
                            staged_is_read: None,
                        },
                    );
                }
                skipped += 1;
                return Ok(());
            }
            let target_id = match rm_ids.resolve_owned(id, mid)? {
                OwnedIdResolution::SameOwner => {
                    if !is_from_self {
                        staged_incoming_by_membership.entry(mid).or_default().push(
                            StagedIncomingTrack {
                                target_id: id,
                                newly_inserted: false,
                                staged_is_read: None,
                            },
                        );
                    }
                    skipped += 1;
                    return Ok(());
                }
                OwnedIdResolution::Use(resolved) => resolved,
            };
            let effective_dk = if !rm_dk_exists
                .query_row(params![&mid[..], dedup_key.as_str()], |x| {
                    x.get::<_, bool>(0)
                })? {
                dedup_key
            } else if !rm_dk_exists.query_row(params![&mid[..], fallback_dk.as_str()], |x| {
                x.get::<_, bool>(0)
            })? {
                fallback_dk
            } else {
                let mut cand = format!("{fallback_dk}#{}", format_uuid_upper(&target_id));
                while rm_dk_exists
                    .query_row(params![&mid[..], cand.as_str()], |x| x.get::<_, bool>(0))?
                {
                    let fresh = new_uuid_v4()?;
                    cand = format!("{fallback_dk}#{}", format_uuid_upper(&fresh));
                }
                cand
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
            if !is_from_self {
                staged_incoming_by_membership
                    .entry(mid)
                    .or_default()
                    .push(StagedIncomingTrack {
                        target_id,
                        newly_inserted: true,
                        staged_is_read: None,
                    });
            }
            newly_inserted_by_membership
                .entry(mid)
                .or_default()
                .insert(target_id);
            bump_max_date(&mut room_max_dates, mid, created_at_ms);
            inserted += 1;
            Ok(())
        },
    )?;

    if !newly_inserted_by_membership.is_empty() {
        let mut sel_room_wm = tx.prepare(
            "SELECT last_read_sort_date_ms, last_read_message_id FROM main.room_memberships WHERE id = ?1;",
        )?;
        let mut sel_rm_rows = tx.prepare(
            "SELECT id, timestamp, created_at_ms, author_kind
             FROM main.room_messages
             WHERE room_membership_id = ?1
             ORDER BY timestamp ASC, created_at_ms ASC, id ASC;",
        )?;
        let mut upd_rm_seq =
            tx.prepare("UPDATE main.room_messages SET admitted_seq = ?2 WHERE id = ?1;")?;
        let mut upd_rm_created =
            tx.prepare("UPDATE main.room_messages SET created_at_ms = ?2 WHERE id = ?1;")?;
        let mut upd_room = tx.prepare(
            "UPDATE main.room_memberships
             SET last_read_sort_date_ms = ?2,
                 last_read_message_id = ?3,
                 unread_count = ?4
             WHERE id = ?1;",
        )?;
        for (mid, newly_inserted_ids) in &newly_inserted_by_membership {
            ctx.check_cancel()?;
            let (meta, has_header) = match membership_meta.get(mid).copied() {
                Some(m) => (m, true),
                None => {
                    let Some(pre_wm) = sel_room_wm
                        .query_row([&mid[..]], |r| {
                            Ok(LocalReadWatermark {
                                sort_date_ms: r.get(0)?,
                                message_id: crate::db::opt_blob_uuid(r, 1)?,
                            })
                        })
                        .optional()?
                    else {
                        continue;
                    };
                    (
                        StagedConversationMeta {
                            existed_locally: true,
                            pre_local_watermark: pre_wm,
                            staged_unread_count: 0,
                            staged_unread_mention_count: 0,
                        },
                        false,
                    )
                }
            };
            let mut all_rows = Vec::new();
            let mut rows = sel_rm_rows.query([&mid[..]])?;
            while let Some(r) = rows.next()? {
                let ts: u32 = r.get(1)?;
                let created_ms: i64 = r.get(2)?;
                let author_kind: String = r.get(3)?;
                all_rows.push(MainConversationRow {
                    id: main_blob_16(r, 0)?,
                    sort_date_ms: room_post_sort_ms(ts, created_ms),
                    is_incoming: author_kind != "self_local",
                    contains_self_mention: false,
                    mention_seen: false,
                });
            }
            drop(rows);
            let staged_in = staged_incoming_by_membership
                .get(mid)
                .map(Vec::as_slice)
                .unwrap_or(&[]);
            let (updates, sort_bumps, new_wm, final_unread, _) = plan_conversation_resequence(
                meta,
                has_header,
                &all_rows,
                newly_inserted_ids,
                staged_in,
                &mut seq,
            );
            for (rm_id, new_seq) in updates {
                upd_rm_seq.execute(params![&rm_id[..], new_seq])?;
            }
            if let Some(wm_ms) = new_wm.sort_date_ms {
                for (rm_id, bumped_ms) in sort_bumps {
                    if bumped_ms.div_euclid(1_000) == wm_ms.div_euclid(1_000) {
                        upd_rm_created.execute(params![&rm_id[..], bumped_ms])?;
                        bump_max_date(&mut room_max_dates, *mid, bumped_ms);
                    }
                }
            }
            upd_room.execute(params![
                &mid[..],
                new_wm.sort_date_ms,
                new_wm.message_id.as_ref().map(|b| &b[..]),
                final_unread,
            ])?;
        }
    }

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
    Ok(room_max_dates)
}

fn commit_saved_trace_paths(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    let mut find_existing_path = tx.prepare(
        "SELECT id, is_auto_return FROM main.saved_trace_paths WHERE radio_id = ?1 AND path_bytes = ?2 AND hash_width = ?3 LIMIT 1;",
    )?;
    let mut upd_auto_return = tx.prepare(
        "UPDATE main.saved_trace_paths SET is_auto_return = 1 WHERE id = ?1 AND is_auto_return = 0;",
    )?;
    let mut path_ids = IdResolver::new(tx, "saved_trace_paths")?;
    let mut run_ids = IdResolver::with_owner(tx, "trace_path_runs", "saved_path_id")?;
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
    let mut ins_path = tx.prepare("INSERT INTO main.saved_trace_paths (id, radio_id, name, path_bytes, hash_width, is_auto_return, created_at_ms) SELECT ?3, ?2, name, path_bytes, hash_width, is_auto_return, created_at_ms FROM staging.saved_trace_paths WHERE rowid = ?1;")?;
    let mut ins_run = tx.prepare("INSERT OR IGNORE INTO main.trace_path_runs (id, saved_path_id, run_at_ms, success, round_trip_ms, hops_data, end_snr) SELECT ?3, ?2, run_at_ms, success, round_trip_ms, hops_data, end_snr FROM staging.trace_path_runs WHERE rowid = ?1;")?;

    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, path_bytes, hash_width, is_auto_return FROM staging.saved_trace_paths ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, id) = (r.get::<_, i64>(0)?, staged_blob_16(r, 1)?);
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 2)?) else {
                skipped += 1;
                return Ok(());
            };
            let (path_bytes, hash_width, staged_auto_return): (Vec<u8>, i64, bool) =
                (r.get(3)?, r.get(4)?, r.get(5)?);
            let existing = find_existing_path
                .query_row(params![&rid[..], &path_bytes, hash_width], |x| {
                    Ok((crate::db::blob_uuid(x, 0)?, x.get::<_, bool>(1)?))
                })
                .optional()?;
            let (target_path_id, is_existing, updated_meta) = match existing {
                Some((eid, local_auto_return)) => {
                    let upgraded = !local_auto_return
                        && staged_auto_return
                        && upd_auto_return.execute([&eid[..]])? > 0;
                    (eid, true, upgraded)
                }
                None => {
                    let target_id = path_ids.fresh(id)?;
                    ins_path.execute(params![rowid, &rid[..], &target_id[..]])?;
                    inserted += 1;
                    (target_id, false, false)
                }
            };
            let (mut appended, mut r_rows) = (false, sel_runs.query([&id[..]])?);
            while let Some(rr) = r_rows.next()? {
                let run_rowid: i64 = rr.get(0)?;
                let run_id = staged_blob_16(rr, 1)?;
                let target_run_id = match run_ids.owner(&run_id)? {
                    Some(owner) if owner == target_path_id => continue,
                    Some(_) => {
                        if exists_matching_run
                            .query_row(params![run_rowid, &target_path_id[..]], |x| {
                                x.get::<_, bool>(0)
                            })?
                        {
                            continue;
                        }
                        run_ids.remint()?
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
    let mut ids = IdResolver::new(tx, "blocked_channel_senders")?;
    let mut ins = tx.prepare(
        "INSERT INTO main.blocked_channel_senders (id, name, radio_id, blocked_at_ms)
         SELECT ?3, name, ?2, blocked_at_ms FROM staging.blocked_channel_senders WHERE rowid = ?1
         ON CONFLICT(radio_id, name) DO NOTHING;",
    )?;
    let (mut inserted, mut skipped) = (0usize, 0usize);
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id FROM staging.blocked_channel_senders ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, bid) = (r.get::<_, i64>(0)?, staged_blob_16(r, 1)?);
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 2)?) else {
                skipped += 1;
                return Ok(());
            };
            let target_id = ids.fresh(bid)?;
            if ins.execute(params![rowid, &rid[..], &target_id[..]])? > 0 {
                inserted += 1;
            } else {
                skipped += 1;
            }
            Ok(())
        },
    )?;
    ctx.result.record(
        BackupModelKind::BlockedChannelSenders,
        inserted,
        0,
        skipped,
        0,
    );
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
    let mut snap_ids = IdResolver::with_owner(tx, "local_node_status_snapshots", "self_radio_id")?;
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
            let target_id = match snap_ids.resolve_opt_owned(id, owner)? {
                OwnedIdResolution::SameOwner => return Ok(()),
                OwnedIdResolution::Use(resolved) => resolved,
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
            let new_id = new_uuid_v4()?;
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
