use crate::backup::{
    UnlinkGuard,
    dto::{BackupModelKind, ConnectionMethodDto},
    preferences::BackupUserDefaultsDto,
    serde_codecs::node_status_snapshot_key,
    stage::StagedBackup,
};
use crate::channel_slots::canonical_channel_secret;
use crate::codec::uuid_v4::{UuidBytes, new_uuid_v4};
use crate::db::SqliteStore;
use crate::error::{BackupError, StorageError};
use crate::store::{
    channels::CHANNEL_SELECT_COLS,
    contacts::CONTACT_SELECT_COLS,
    devices::{RADIO_SELECT_COLS, insert_radio_endpoints_tx, insert_radio_regions_tx},
    diagnostics::SNAPSHOT_SELECT_COLS,
    discovered_nodes::{DISCOVERED_NODE_SELECT_COLS, MAX_DISCOVERED_NODES},
    messages::{MESSAGE_COLS, MESSAGE_REPEAT_SELECT_COLS},
    reactions::REACTION_SELECT_COLS,
    rooms::{ROOM_MESSAGE_REPLAY_SQL, ROOM_MESSAGE_SELECT_COLS, SESSION_SELECT_COLS},
    watchlist::zc_vcontact_public_key,
};
use crate::{
    BackupDeviceCandidate, ChannelFloodScope, RadioIdMappingPlan, build_radio_id_mapping,
    remap_radio_id,
};
use mc1_codecs::media::{
    MCO_IMAGE_APP_DATA_TYPE, MESH_SEQ_APP_DATA_TYPE, MessageTransport,
    classify_channel_datagram_for_transport, datagram_match_window,
};
use mc1_codecs::reactions::format_reaction_summary;
use mc1_codecs::{ContactId, PublicKey, RadioId, content_based_dedup_key, format_uuid_upper};
use meshcore::{
    ContactFlags, MAX_PATH_BYTES, MeshPath, protocol_limits::MAX_USABLE_NAME_BYTES, utf8_prefix,
};
use rusqlite::{OptionalExtension, Row, Transaction, TransactionBehavior, params, types::Type};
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

fn remap_msg_target(
    cid: &mut Option<UuidBytes>,
    ch_idx: &mut Option<u8>,
    mut dk: Option<&mut Option<String>>,
    rid: UuidBytes,
    contact_id_map: &HashMap<UuidBytes, UuidBytes>,
    channel_remap: &HashMap<(UuidBytes, u8), u8>,
) {
    if let Some(old_c) = *cid
        && let Some(&new_c) = contact_id_map.get(&old_c)
    {
        *cid = Some(new_c);
        if let Some(ref mut slot) = dk {
            **slot = slot
                .take()
                .map(|k| rewrite_dm_dedup_key(&k, &old_c, &new_c));
        }
    }
    if let Some(old_i) = *ch_idx
        && let Some(&new_i) = channel_remap.get(&(rid, old_i))
    {
        *ch_idx = Some(new_i);
        if let Some(ref mut slot) = dk {
            **slot = slot
                .take()
                .map(|k| rewrite_channel_dedup_key(&k, old_i, new_i));
        }
    }
}

fn clamp_u32(v: i64) -> u32 {
    v.clamp(0, i64::from(u32::MAX)) as u32
}

fn remap_id(map: &HashMap<UuidBytes, UuidBytes>, id: UuidBytes) -> UuidBytes {
    map.get(&id).copied().unwrap_or(id)
}

fn bump_max_date<K: Eq + std::hash::Hash>(map: &mut HashMap<K, f64>, key: K, dt: f64) {
    map.entry(key).and_modify(|m| *m = m.max(dt)).or_insert(dt);
}

pub fn commit_staged_backup(
    store: &SqliteStore,
    mut staged: StagedBackup,
    now_unix: u32,
    local_user_defaults: Option<&mut BackupUserDefaultsDto>,
    cancel: &AtomicBool,
) -> Result<ImportResult, BackupError> {
    let staged_defaults = staged.user_defaults.take();
    let (staging_path, vfs_cleanup) = staged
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
        struct DetachGuard<'a>(&'a mut rusqlite::Connection);
        impl Drop for DetachGuard<'_> {
            fn drop(&mut self) {
                let _ = self.0.execute_batch("DETACH DATABASE staging;");
            }
        }
        conn.execute("ATTACH DATABASE ?1 AS staging;", [path_str])?;
        let detach_guard = DetachGuard(conn);
        let tx = detach_guard
            .0
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let val = execute_import_dag(&tx, now_unix, cancel)?;
        tx.commit()?;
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
        "SELECT EXISTS(SELECT 1 FROM pending_radio_erases);",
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

    let contact_id_map = commit_contacts_and_avatars(tx, &mut ctx, now_unix)?;
    let (ch_remap, dropped_channels) = commit_channels_and_dropped(tx, &mut ctx, &max_ch_by_radio)?;
    let (session_id_map, all_session_ids) = commit_sessions(tx, &mut ctx)?;
    let msg_out = commit_messages(tx, &mut ctx, &contact_id_map, &ch_remap, &dropped_channels)?;
    commit_repeats_and_reactions(
        tx,
        &mut ctx,
        &contact_id_map,
        &ch_remap,
        &dropped_channels,
        &msg_out,
    )?;
    let room_max_dates = commit_room_messages(tx, &mut ctx, &session_id_map, &all_session_ids)?;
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
    pub last_msg: Option<f64>,
    pub last_heard: u32,
    pub last_mod: u32,
    pub id: UuidBytes,
}

pub(crate) fn avatar_outranks(lhs: AvatarRank, rhs: AvatarRank) -> bool {
    let l_msg = lhs.last_msg.unwrap_or(f64::NEG_INFINITY);
    let r_msg = rhs.last_msg.unwrap_or(f64::NEG_INFINITY);
    l_msg
        .total_cmp(&r_msg)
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
        "SELECT rowid, id, public_key, last_message_date, last_heard_timestamp, last_modified FROM staging.contacts WHERE avatar_image_data IS NOT NULL AND LENGTH(avatar_image_data) > 0 AND LENGTH(public_key) > 0 ORDER BY rowid ASC;",
        [],
        |r| {
            let rowid: i64 = r.get(0)?;
            let rank = AvatarRank {
                last_msg: r.get(3)?,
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
        max_ch: u8,
        methods_json: String,
        regions_json: String,
        node_name: String,
        is_active: bool,
        last_connected: f64,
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
        "SELECT rowid, radio_id, public_key, max_channels, connection_methods_json, known_regions_json, node_name, is_active, last_connected FROM staging.devices ORDER BY rowid ASC;",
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
                max_ch: u8::try_from(r.get::<_, i64>(3)?.clamp(0, i64::from(u8::MAX)))
                    .unwrap_or(u8::MAX),
                methods_json: r.get(4)?,
                regions_json: r.get(5)?,
                node_name: r.get(6)?,
                is_active: r.get(7)?,
                last_connected: r.get(8)?,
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
    let insert_sql = format!(
        "INSERT INTO main.radios ({RADIO_SELECT_COLS}) SELECT ?1, ?2, public_key, node_name, firmware_version, firmware_version_string, manufacturer_name, build_date, max_contacts, max_channels, frequency, bandwidth, spreading_factor, coding_rate, tx_power, max_tx_power, 0.0, 0.0, 0, client_repeat, path_hash_mode, default_flood_scope_name, pre_repeat_frequency, pre_repeat_bandwidth, pre_repeat_spreading_factor, pre_repeat_coding_rate, manual_add_contacts, auto_add_config, auto_add_max_hops, multi_acks, telemetry_mode_base, telemetry_mode_loc, telemetry_mode_env, advert_location_policy, last_connected, last_contact_sync, 0, ocv_preset, applied_radio_preset_id, custom_ocv_array_string FROM staging.devices WHERE rowid = ?3;"
    );
    let mut insert_stmt = tx.prepare(&insert_sql)?;
    for &idx in &plan.unmatched_indices {
        let dev = &staging_rows[idx];
        let target_rid = remap_radio_id(&plan.mapping, RadioId(dev.rid)).0;
        let mut methods: Vec<ConnectionMethodDto> = serde_json::from_str(&dev.methods_json)?;
        methods.retain(|m| !m.is_bluetooth());
        let regions: Vec<String> = serde_json::from_str(&dev.regions_json)?;
        let new_id = new_uuid_v4()?;
        insert_stmt.execute(params![&new_id[..], &target_rid[..], dev.rowid])?;
        insert_radio_endpoints_tx(tx, &target_rid, &methods)?;
        insert_radio_regions_tx(tx, &target_rid, &regions)?;
        valid_radios.insert(target_rid);
    }
    result.record(
        BackupModelKind::Devices,
        plan.unmatched_indices.len(),
        0,
        plan.duplicate_device_count,
        0,
    );

    staging_rows.sort_by(|a, b| {
        b.is_active
            .cmp(&a.is_active)
            .then_with(|| b.last_connected.total_cmp(&a.last_connected))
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

fn commit_sessions(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(HashMap<UuidBytes, UuidBytes>, HashSet<UuidBytes>), BackupError> {
    let ins_sql = format!(
        "INSERT INTO main.remote_node_sessions ({SESSION_SELECT_COLS})
         SELECT ?3, ?2, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_date, last_battery_millivolts, last_uptime_seconds, last_noise_floor, unread_count, notification_level, is_pinned, last_rx_airtime_seconds, neighbor_count, last_sync_timestamp, last_message_date
         FROM staging.remote_node_sessions WHERE rowid = ?1
         ON CONFLICT(radio_id, public_key) DO NOTHING;"
    );
    let mut ins = tx.prepare(&ins_sql)?;
    let mut ids = IdResolver::new(tx, "remote_node_sessions")?;
    let mut find_id = tx.prepare(
        "SELECT id FROM main.remote_node_sessions WHERE radio_id = ?1 AND public_key = ?2;",
    )?;
    let mut upd = tx.prepare(
        "UPDATE main.remote_node_sessions SET
             unread_count = MAX(main.remote_node_sessions.unread_count, s.unread_count),
             notification_level = CASE WHEN main.remote_node_sessions.notification_level = 2 AND s.notification_level != 2 THEN s.notification_level ELSE main.remote_node_sessions.notification_level END,
             is_pinned = CASE WHEN s.is_pinned != 0 THEN 1 ELSE main.remote_node_sessions.is_pinned END,
             last_sync_timestamp = MAX(main.remote_node_sessions.last_sync_timestamp, s.last_sync_timestamp),
             last_message_date = CASE WHEN s.last_message_date IS NOT NULL AND (main.remote_node_sessions.last_message_date IS NULL OR main.remote_node_sessions.last_message_date < s.last_message_date) THEN s.last_message_date ELSE main.remote_node_sessions.last_message_date END
         FROM staging.remote_node_sessions s
         WHERE main.remote_node_sessions.id = ?1 AND s.rowid = ?2 AND (
             main.remote_node_sessions.unread_count < s.unread_count
             OR (main.remote_node_sessions.notification_level = 2 AND s.notification_level != 2)
             OR (main.remote_node_sessions.is_pinned = 0 AND s.is_pinned != 0)
             OR main.remote_node_sessions.last_sync_timestamp < s.last_sync_timestamp
             OR (s.last_message_date IS NOT NULL AND (main.remote_node_sessions.last_message_date IS NULL OR main.remote_node_sessions.last_message_date < s.last_message_date))
         );",
    )?;

    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    let (mut id_map, mut all_session_ids) = (HashMap::new(), HashSet::new());
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, public_key FROM staging.remote_node_sessions ORDER BY rowid ASC;",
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
                all_session_ids.insert(target_id);
                if target_id != bid {
                    id_map.insert(bid, target_id);
                }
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
            all_session_ids.insert(loc_id);
            if loc_id != bid {
                id_map.insert(bid, loc_id);
            }
            Ok(())
        },
    )?;
    ctx.result.record(
        BackupModelKind::RemoteNodeSessions,
        inserted,
        merged,
        skipped,
        0,
    );
    Ok((id_map, all_session_ids))
}

const LAST_HEARD_CLAMP_WINDOW_SECONDS: u32 = 300;

fn commit_contacts_and_avatars(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    now_unix: u32,
) -> Result<HashMap<UuidBytes, UuidBytes>, BackupError> {
    let v_keys = v_contact_keys_by_radio(tx)?;
    let avatar_winners = load_avatar_winners(tx)?;
    let ins_sql = format!(
        "INSERT INTO main.contacts ({CONTACT_SELECT_COLS})
         SELECT ?6, ?2, public_key, name, type_raw_value, ?3, out_path_length, out_path, last_advert_timestamp, latitude, longitude, last_modified, ?4, nickname, is_blocked, is_muted, is_pinned, last_message_date, unread_count, unread_mention_count, ocv_preset, custom_ocv_array_string, ?5, my_node_firmware_version
         FROM staging.contacts WHERE rowid = ?1
         ON CONFLICT(radio_id, public_key) DO NOTHING;"
    );
    let mut ins = tx.prepare(&ins_sql)?;
    let mut ids = IdResolver::new(tx, "contacts")?;
    let mut find_id =
        tx.prepare("SELECT id FROM main.contacts WHERE radio_id = ?1 AND public_key = ?2;")?;
    let mut upd = tx.prepare(
        "UPDATE main.contacts SET
             nickname = COALESCE(main.contacts.nickname, s.nickname),
             is_blocked = CASE WHEN s.is_blocked != 0 THEN 1 ELSE main.contacts.is_blocked END,
             is_muted = CASE WHEN s.is_muted != 0 THEN 1 ELSE main.contacts.is_muted END,
             flags = CASE WHEN (s.is_favorite != 0 OR (s.flags & ?5) != 0) THEN (main.contacts.flags | ?5) ELSE main.contacts.flags END,
             is_pinned = CASE WHEN s.is_pinned != 0 THEN 1 ELSE main.contacts.is_pinned END,
             last_message_date = CASE WHEN s.last_message_date IS NOT NULL AND (main.contacts.last_message_date IS NULL OR main.contacts.last_message_date < s.last_message_date) THEN s.last_message_date ELSE main.contacts.last_message_date END,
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
             OR (s.last_message_date IS NOT NULL AND (main.contacts.last_message_date IS NULL OR main.contacts.last_message_date < s.last_message_date))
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
    let mut ins_avatar = tx.prepare(
        "INSERT OR IGNORE INTO main.contact_avatars (public_key, image_data, updated_at) SELECT ?1, avatar_image_data, ?2 FROM staging.contacts WHERE rowid = ?3;",
    )?;

    let cli_mask = i64::from(ContactFlags::REMOTE_CLI_ALLOWED.0);
    let fav_bit = i64::from(ContactFlags::FAVORITE.0);
    let upper_heard = now_unix.saturating_add(LAST_HEARD_CLAMP_WINDOW_SECONDS);
    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    let mut contact_id_map = HashMap::new();
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, public_key, flags, last_heard_timestamp, is_my_node, is_favorite FROM staging.contacts ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, bid, pk): (i64, UuidBytes, Vec<u8>) =
                (r.get(0)?, staged_blob_16(r, 1)?, r.get(3)?);
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 2)?) else {
                skipped += 1;
                return Ok(());
            };
            let (b_flags, b_heard, b_is_my_node, b_is_favorite): (i64, u32, bool, bool) = (
                r.get(4)?,
                r.get::<_, Option<i64>>(5)?
                    .map_or(0u32, |v| clamp_u32(v).min(upper_heard)),
                r.get(6)?,
                r.get(7)?,
            );
            let merged_flags = (b_flags | if b_is_favorite { fav_bit } else { 0 }) & !cli_mask;
            let is_v = v_keys
                .get(&rid)
                .is_some_and(|vk| vk.as_slice() == pk.as_slice());
            let mut try_insert_avatar = || -> Result<bool, BackupError> {
                if !pk.is_empty()
                    && let Some(&win_rowid) = avatar_winners.get(&pk)
                {
                    return Ok(ins_avatar.execute(params![
                        pk.as_slice(),
                        f64::from(now_unix),
                        win_rowid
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
                let _ = try_insert_avatar()?;
                if target_id != bid {
                    contact_id_map.insert(bid, target_id);
                }
                inserted += 1;
                return Ok(());
            }
            let loc_id =
                find_id.query_row(params![&rid[..], &pk], |x| crate::db::blob_uuid(x, 0))?;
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
    Ok(contact_id_map)
}

const FIRST_RELOCATABLE_CHANNEL_INDEX: usize = 1;

fn resolve_channel_placement(
    backup_idx: u8,
    occupied: &BTreeSet<u8>,
    max_ch: Option<u8>,
) -> Option<u8> {
    if max_ch.is_none_or(|upper| backup_idx < upper) && !occupied.contains(&backup_idx) {
        return Some(backup_idx);
    }
    let upper = max_ch.map_or_else(
        || occupied.iter().next_back().copied().map_or(0, usize::from),
        usize::from,
    );
    if upper <= FIRST_RELOCATABLE_CHANNEL_INDEX {
        return None;
    }
    (FIRST_RELOCATABLE_CHANNEL_INDEX..upper)
        .filter_map(|c| u8::try_from(c).ok())
        .find(|c| !occupied.contains(c))
}

#[allow(clippy::type_complexity)]
fn commit_channels_and_dropped(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    max_ch_by_radio: &HashMap<UuidBytes, u8>,
) -> Result<(HashMap<(UuidBytes, u8), u8>, HashSet<(UuidBytes, u8)>), BackupError> {
    struct ChMeta {
        id: UuidBytes,
        rid: UuidBytes,
        idx: u8,
        secret: Vec<u8>,
        last_msg: Option<f64>,
        unread: i64,
        mention: i64,
        notif: i64,
        pinned: bool,
        mode: String,
        region: Option<String>,
    }
    let read_meta = |r: &Row<'_>, id: UuidBytes, rid: UuidBytes| -> Result<ChMeta, BackupError> {
        Ok(ChMeta {
            id,
            rid,
            idx: r.get::<_, i64>(2)? as u8,
            secret: r.get(3)?,
            last_msg: r.get(4)?,
            unread: r.get(5)?,
            mention: r.get(6)?,
            notif: r.get(7)?,
            pinned: r.get(8)?,
            mode: r.get(9)?,
            region: r.get(10)?,
        })
    };

    let (mut staged, mut staged_radios) = (Vec::new(), HashSet::new());
    let mut skipped_orphan_radios = 0usize;
    for_each_row(
        tx,
        "SELECT rowid, radio_id, channel_index, secret, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, flood_scope_mode_raw_value, region_scope FROM staging.channels ORDER BY rowid ASC;",
        [],
        |r| {
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 1)?) else {
                skipped_orphan_radios += 1;
                return Ok(());
            };
            staged_radios.insert(rid);
            staged.push((r.get::<_, i64>(0)?, read_meta(r, [0u8; 16], rid)?));
            Ok(())
        },
    )?;
    if staged.is_empty() {
        if skipped_orphan_radios > 0 {
            ctx.result
                .record(BackupModelKind::Channels, 0, 0, skipped_orphan_radios, 0);
        }
        return Ok((HashMap::new(), HashSet::new()));
    }
    staged.sort_by_key(|(_, c)| (c.rid, c.idx));

    let (mut occupied, mut by_idx, mut by_secret, mut locals) = (
        HashMap::<UuidBytes, BTreeSet<u8>>::new(),
        HashMap::new(),
        HashMap::new(),
        Vec::new(),
    );
    for_each_row(
        tx,
        "SELECT id, radio_id, channel_index, secret, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, flood_scope_mode_raw_value, region_scope FROM main.channels;",
        [],
        |r| {
            let rid = main_blob_16(r, 1)?;
            if !staged_radios.contains(&rid) {
                return Ok(());
            }
            let c = read_meta(r, main_blob_16(r, 0)?, rid)?;
            let pos = locals.len();
            occupied.entry(rid).or_default().insert(c.idx);
            by_idx.insert((rid, c.idx), pos);
            if c.secret.iter().any(|&b| b != 0) {
                by_secret.insert((rid, canonical_channel_secret(&c.secret).to_vec()), pos);
            }
            locals.push(c);
            Ok(())
        },
    )?;

    let mut upd = tx.prepare("UPDATE main.channels SET last_message_date = ?2, unread_count = ?3, unread_mention_count = ?4, notification_level = ?5, is_pinned = ?6, flood_scope_mode_raw_value = ?7, region_scope = ?8 WHERE id = ?1;")?;
    let ins_sql = format!(
        "INSERT INTO main.channels ({CHANNEL_SELECT_COLS}) SELECT ?1, ?2, ?3, name, ?5, is_enabled, last_message_date, unread_count, unread_mention_count, notification_level, is_pinned, region_scope, flood_scope_mode_raw_value FROM staging.channels WHERE rowid = ?4;"
    );
    let mut ins = tx.prepare(&ins_sql)?;

    let (mut inserted, mut merged, mut skipped, mut dropped) =
        (0usize, 0usize, skipped_orphan_radios, 0usize);
    let (mut remap, mut dropped_channels) = (HashMap::new(), HashSet::new());
    for (rowid, mut c) in staged {
        ctx.check_cancel()?;
        let canon_secret = canonical_channel_secret(&c.secret);
        let stable = canon_secret.iter().any(|&b| b != 0);
        let matched = if stable {
            by_secret.get(&(c.rid, canon_secret.to_vec()))
        } else {
            by_idx.get(&(c.rid, c.idx))
        }
        .copied();
        if let Some(pos) = matched {
            let loc = &mut locals[pos];
            let mut changed = false;
            if let Some(bd) = c.last_msg
                && loc.last_msg.is_none_or(|ld| ld < bd)
            {
                (loc.last_msg, changed) = (Some(bd), true);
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
            if ChannelFloodScope::recompose(&loc.mode, loc.region.as_deref())
                == ChannelFloodScope::Inherit
            {
                match ChannelFloodScope::recompose(&c.mode, c.region.as_deref()) {
                    ChannelFloodScope::Inherit => {}
                    ChannelFloodScope::AllRegions => {
                        (loc.mode, loc.region, changed) = ("allRegions".to_owned(), None, true);
                    }
                    ChannelFloodScope::Region(name) => {
                        (loc.mode, loc.region, changed) = ("specific".to_owned(), Some(name), true);
                    }
                }
            }
            if changed {
                upd.execute(params![
                    &loc.id[..],
                    loc.last_msg,
                    loc.unread,
                    loc.mention,
                    loc.notif,
                    loc.pinned,
                    &loc.mode,
                    loc.region.as_deref()
                ])?;
                merged += 1;
            } else {
                skipped += 1;
            }
            if loc.idx != c.idx {
                remap.insert((c.rid, c.idx), loc.idx);
            }
            continue;
        }
        let occ = occupied.entry(c.rid).or_default();
        let Some(place) =
            resolve_channel_placement(c.idx, occ, max_ch_by_radio.get(&c.rid).copied())
        else {
            dropped += 1;
            dropped_channels.insert((c.rid, c.idx));
            continue;
        };
        let new_id = new_uuid_v4()?;
        ins.execute(params![
            &new_id[..],
            &c.rid[..],
            i64::from(place),
            rowid,
            canon_secret
        ])?;
        occ.insert(place);
        let pos = locals.len();
        by_idx.insert((c.rid, place), pos);
        if stable {
            by_secret.insert((c.rid, canonical_channel_secret(&c.secret).to_vec()), pos);
        }
        if place != c.idx {
            remap.insert((c.rid, c.idx), place);
        }
        c.id = new_id;
        c.idx = place;
        locals.push(c);
        ctx.result
            .channel_slots_affected_by_import
            .entry(locals[pos].rid)
            .or_default()
            .insert(place);
        inserted += 1;
    }
    ctx.result.record(
        BackupModelKind::Channels,
        inserted,
        merged,
        skipped,
        dropped,
    );
    Ok((remap, dropped_channels))
}

struct SkippedIncomingPath {
    local_id: UuidBytes,
    created_at: f64,
    path_nodes: Option<Vec<u8>>,
    path_length: i64,
    snr: Option<f64>,
    rssi: Option<i64>,
}

#[derive(Default)]
struct CommitMessagesOutput {
    all_message_ids: HashSet<UuidBytes>,
    message_id_map: HashMap<UuidBytes, UuidBytes>,
    skipped_incoming_paths: Vec<SkippedIncomingPath>,
    contact_max_dates: HashMap<UuidBytes, f64>,
    channel_max_dates: HashMap<(UuidBytes, u8), f64>,
}

struct VisibleSortDateCandidate<'a> {
    cid: Option<UuidBytes>,
    ch_idx: Option<u8>,
    rid: UuidBytes,
    has_reaction_target: bool,
    text: &'a str,
    dir: i64,
    status: i64,
    sort_date: f64,
}

fn record_visible_message_sort_date(
    out: &mut CommitMessagesOutput,
    candidate: VisibleSortDateCandidate<'_>,
) {
    let is_dm = candidate.ch_idx.is_none();
    if crate::store::reactions::is_hidden_reaction_row(
        candidate.has_reaction_target,
        candidate.text,
        candidate.dir,
        candidate.status,
        is_dm,
    ) {
        return;
    }
    if let Some(c) = candidate.cid {
        bump_max_date(&mut out.contact_max_dates, c, candidate.sort_date);
    }
    if let Some(cidx) = candidate.ch_idx {
        bump_max_date(
            &mut out.channel_max_dates,
            (candidate.rid, cidx),
            candidate.sort_date,
        );
    }
}

fn commit_messages(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    contact_id_map: &HashMap<UuidBytes, UuidBytes>,
    channel_remap: &HashMap<(UuidBytes, u8), u8>,
    dropped_channels: &HashSet<(UuidBytes, u8)>,
) -> Result<CommitMessagesOutput, BackupError> {
    let mut null_dk_incoming = load_local_null_dedup_incoming(tx)?;
    let mut skipped_dg_by_key: HashMap<(UuidBytes, String), UuidBytes> = HashMap::new();
    let mut out = CommitMessagesOutput::default();
    let mut skipped_outgoing_reactions: Vec<(UuidBytes, Option<UuidBytes>, Option<String>)> =
        Vec::new();
    let mut pending_ref_remaps: Vec<(UuidBytes, Option<UuidBytes>, Option<UuidBytes>)> = Vec::new();
    let (mut stored_dg, mut accepted_dg) = (
        HashMap::<(UuidBytes, u8), DatagramBuckets>::new(),
        HashMap::<DatagramBucketKey, Vec<(u32, UuidBytes)>>::new(),
    );
    let (mut inserted, mut skipped, mut dropped) = (0usize, 0usize, 0usize);

    let mut msg_ids = IdResolver::with_owner(tx, "messages", "radio_id")?;
    let mut find_matching_outgoing = tx.prepare(
        "SELECT id FROM main.messages
         WHERE radio_id = ?1
           AND direction_raw_value = 1
           AND contact_id IS ?2
           AND channel_index IS ?3
           AND timestamp = ?4
           AND created_at = ?5
           AND text = ?6
         LIMIT 1;",
    )?;
    let mut find_incoming_by_dk = tx.prepare(
        "SELECT MIN(id) FROM main.messages WHERE deduplication_key = ?1 AND radio_id = ?2 AND direction_raw_value != 1;",
    )?;
    let ins_sql = format!(
        "INSERT INTO main.messages ({MESSAGE_COLS})
         SELECT ?8, ?2, ?3, ?4, text, timestamp, created_at, sort_date, direction_raw_value, status_raw_value, text_type_raw_value, ack_code, path_length, snr, rssi, path_nodes, sender_key_prefix, sender_node_name, is_read, ?5, round_trip_time, heard_repeats, send_count, retry_attempt, max_retry_attempts, ?6, link_preview_url, link_preview_title, contains_self_mention, mention_seen, failure_seen, timestamp_corrected, sender_timestamp, reaction_summary, ?7, reaction_sender_name, route_type_raw_value, region_scope, region_scope_matches_json, transport_raw_value
         FROM staging.messages WHERE rowid = ?1;"
    );
    let mut ins = tx.prepare(&ins_sql)?;

    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, contact_id, channel_index, text, timestamp, created_at, direction_raw_value, path_length, snr, rssi, path_nodes, sender_node_name, deduplication_key, sender_timestamp, reaction_target_message_id, reaction_sender_name, reply_to_id, transport_raw_value, sort_date, status_raw_value FROM staging.messages ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, id) = (r.get::<_, i64>(0)?, staged_blob_16(r, 1)?);
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 2)?) else {
                skipped += 1;
                return Ok(());
            };
            let (mut cid, mut ch_idx) = (
                staged_opt_blob_16(r, 3)?,
                r.get::<_, Option<i64>>(4)?.map(|v| v as u8),
            );
            if let Some(cidx) = ch_idx
                && dropped_channels.contains(&(rid, cidx))
            {
                dropped += 1;
                return Ok(());
            }
            let text: String = r.get(5)?;
            let (ts, created_at, dir) = (
                clamp_u32(r.get(6)?),
                r.get::<_, f64>(7)?,
                r.get::<_, i64>(8)?,
            );
            let (path_len, snr, rssi, path_nodes): (
                i64,
                Option<f64>,
                Option<i64>,
                Option<Vec<u8>>,
            ) = (r.get(9)?, r.get(10)?, r.get(11)?, r.get(12)?);
            let (sender, mut dk): (Option<String>, Option<String>) = (r.get(13)?, r.get(14)?);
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
            let transport = MessageTransport::from_i64(r.get(19)?);
            let (sort_date, status): (f64, i64) = (r.get(20)?, r.get(21)?);

            remap_msg_target(
                &mut cid,
                &mut ch_idx,
                Some(&mut dk),
                rid,
                contact_id_map,
                channel_remap,
            );

            let mut dg = None;
            let mut in_key_for_null_dk = None;
            let target_id = if dir == 1 {
                match msg_ids.owner(&id)? {
                    Some(owner) if owner == rid => {
                        out.all_message_ids.insert(id);
                        if rx_target.is_some() || rx_sender.is_some() {
                            skipped_outgoing_reactions.push((id, rx_target, rx_sender));
                        }
                        skipped += 1;
                        return Ok(());
                    }
                    Some(_) => {
                        if let Some(existing_id) = find_matching_outgoing
                            .query_row(
                                params![
                                    &rid[..],
                                    cid.as_ref().map(|b| &b[..]),
                                    ch_idx.map(i64::from),
                                    i64::from(ts),
                                    created_at,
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
                            if rx_target.is_some() || rx_sender.is_some() {
                                skipped_outgoing_reactions.push((
                                    existing_id,
                                    rx_target,
                                    rx_sender,
                                ));
                            }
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
                let in_dk = dk.clone().unwrap_or_else(|| {
                    content_based_dedup_key(
                        cid.map(ContactId).as_ref(),
                        ch_idx,
                        sender.as_deref(),
                        ts,
                        &text,
                    )
                });
                let in_key = (rid, in_dk);
                dg = (dir == 0 && ch_idx.is_some())
                    .then(|| {
                        classify_channel_datagram_for_transport(
                            transport,
                            &text,
                            ts,
                            sts,
                            sender.as_deref(),
                        )
                    })
                    .flatten();
                let is_clockless = match dg.as_ref().map(|(dt, _)| *dt) {
                    Some(MCO_IMAGE_APP_DATA_TYPE) => true,
                    Some(MESH_SEQ_APP_DATA_TYPE) => sts.unwrap_or(ts) == 0,
                    _ => false,
                };

                let mut skip_incoming = |win: UuidBytes| {
                    if win != id {
                        out.message_id_map.insert(id, win);
                    }
                    out.all_message_ids.insert(win);
                    out.skipped_incoming_paths.push(SkippedIncomingPath {
                        local_id: win,
                        created_at,
                        path_nodes: path_nodes.clone(),
                        path_length: path_len,
                        snr,
                        rssi,
                    });
                    skipped += 1;
                };
                if !is_clockless {
                    let db_match = find_incoming_by_dk
                        .query_row(params![in_key.1.as_str(), &rid[..]], |x| {
                            crate::db::opt_blob_uuid(x, 0)
                        })?;
                    let mem_match = null_dk_incoming
                        .get(&in_key)
                        .copied()
                        .into_iter()
                        .chain(skipped_dg_by_key.get(&in_key).copied())
                        .min();
                    let existing = [db_match, mem_match].into_iter().flatten().min();
                    if let Some(win) = existing {
                        skip_incoming(win);
                        return Ok(());
                    }
                }
                if dir == 0
                    && let (Some(cidx), Some((dt, blob))) = (ch_idx, dg.clone())
                {
                    let bkey = (rid, cidx, dt, blob);
                    if let Entry::Vacant(e) = stored_dg.entry((rid, cidx)) {
                        e.insert(load_stored_datagrams(tx, &rid, cidx)?);
                    }
                    let win = datagram_match_window(ts);
                    let in_win = |v: &Vec<(u32, UuidBytes)>| {
                        v.iter()
                            .find(|(cts, _)| win.contains(cts))
                            .map(|(_, mid)| *mid)
                    };
                    if let Some(match_id) = stored_dg
                        .get(&(rid, cidx))
                        .and_then(|m| m.get(&bkey))
                        .and_then(in_win)
                        .or_else(|| accepted_dg.get(&bkey).and_then(in_win))
                    {
                        skip_incoming(match_id);
                        skipped_dg_by_key
                            .entry(in_key)
                            .and_modify(|cur| *cur = (*cur).min(match_id))
                            .or_insert(match_id);
                        return Ok(());
                    }
                }
                let target_id = match msg_ids.resolve_owned(id, rid)? {
                    OwnedIdResolution::SameOwner => {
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
                };
                if dk.is_none() {
                    in_key_for_null_dk = Some(in_key);
                }
                target_id
            };

            out.all_message_ids.insert(target_id);
            ins.execute(params![
                rowid,
                &rid[..],
                cid.as_ref().map(|b| &b[..]),
                ch_idx.map(i64::from),
                reply_to.as_ref().map(|b| &b[..]),
                dk.as_deref(),
                rx_target.as_ref().map(|b| &b[..]),
                &target_id[..],
            ])?;
            if let Some(in_key) = in_key_for_null_dk {
                null_dk_incoming
                    .entry(in_key)
                    .and_modify(|cur| *cur = (*cur).min(target_id))
                    .or_insert(target_id);
            }
            inserted += 1;
            record_visible_message_sort_date(
                &mut out,
                VisibleSortDateCandidate {
                    cid,
                    ch_idx,
                    rid,
                    has_reaction_target: rx_target.is_some(),
                    text: &text,
                    dir,
                    status,
                    sort_date,
                },
            );
            if reply_to.is_some() || rx_target.is_some() {
                pending_ref_remaps.push((target_id, reply_to, rx_target));
            }
            if let (Some(cidx), Some((dt, blob))) = (ch_idx, dg) {
                accepted_dg
                    .entry((rid, cidx, dt, blob))
                    .or_default()
                    .push((ts, target_id));
            }
            Ok(())
        },
    )?;

    if !pending_ref_remaps.is_empty() && !out.message_id_map.is_empty() {
        let mut upd_refs = tx.prepare(
            "UPDATE main.messages SET reply_to_id = ?2, reaction_target_message_id = ?3 WHERE id = ?1;",
        )?;
        for (id, reply_to, rx_target) in pending_ref_remaps {
            let new_reply = reply_to.map(|x| remap_id(&out.message_id_map, x));
            let new_rx = rx_target.map(|x| remap_id(&out.message_id_map, x));
            if new_reply != reply_to || new_rx != rx_target {
                upd_refs.execute(params![
                    &id[..],
                    new_reply.as_ref().map(|b| &b[..]),
                    new_rx.as_ref().map(|b| &b[..]),
                ])?;
            }
        }
    }
    let mut merged = 0usize;
    if !skipped_outgoing_reactions.is_empty() {
        let mut upd = tx.prepare(
            "UPDATE main.messages SET reaction_target_message_id = COALESCE(reaction_target_message_id, ?2), reaction_sender_name = COALESCE(reaction_sender_name, ?3) WHERE id = ?1 AND ((reaction_target_message_id IS NULL AND ?2 IS NOT NULL) OR (reaction_sender_name IS NULL AND ?3 IS NOT NULL));",
        )?;
        for (id, target_id, sender_name) in skipped_outgoing_reactions {
            let target = target_id.map(|t| remap_id(&out.message_id_map, t));
            if upd.execute(params![
                &id[..],
                target.as_ref().map(|b| &b[..]),
                sender_name.as_deref(),
            ])? > 0
            {
                merged += 1;
            }
        }
    }
    skipped = skipped.saturating_sub(merged);

    ctx.result.record(
        BackupModelKind::Messages,
        inserted,
        merged,
        skipped,
        dropped,
    );
    Ok(out)
}

fn commit_reactions_and_recompute(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
    contact_id_map: &HashMap<UuidBytes, UuidBytes>,
    channel_remap: &HashMap<(UuidBytes, u8), u8>,
    dropped_channels: &HashSet<(UuidBytes, u8)>,
    msg_out: &CommitMessagesOutput,
    affected_messages: &mut HashSet<UuidBytes>,
) -> Result<(), BackupError> {
    let (mut rx_ins, mut rx_skip, mut rx_drop) = (0usize, 0usize, 0usize);
    let mut rx_ids = IdResolver::with_owner(tx, "reactions", "message_id")?;
    let ins_rx_sql = format!(
        "INSERT INTO main.reactions ({REACTION_SELECT_COLS}) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10) ON CONFLICT(message_id, sender_name, emoji) DO NOTHING;"
    );
    let mut ins_rx = tx.prepare(&ins_rx_sql)?;
    let sel_rx_sql =
        format!("SELECT {REACTION_SELECT_COLS} FROM staging.reactions ORDER BY rowid ASC;");
    for_each_row(tx, &sel_rx_sql, [], |r| {
        ctx.check_cancel()?;
        let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 9)?) else {
            rx_skip += 1;
            return Ok(());
        };
        let mut ch_idx = r.get::<_, Option<i64>>(7)?.map(|v| v as u8);
        if let Some(cidx) = ch_idx
            && dropped_channels.contains(&(rid, cidx))
        {
            rx_drop += 1;
            return Ok(());
        }
        let id = staged_blob_16(r, 0)?;
        let mid = remap_id(&msg_out.message_id_map, staged_blob_16(r, 1)?);
        if !msg_out.all_message_ids.contains(&mid) {
            rx_skip += 1;
            return Ok(());
        }
        let target_id = match rx_ids.resolve_owned(id, mid)? {
            OwnedIdResolution::SameOwner => {
                rx_skip += 1;
                return Ok(());
            }
            OwnedIdResolution::Use(resolved) => resolved,
        };
        let (emoji, sender, mhash, raw_text): (String, String, String, String) =
            (r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?);
        let received_at: f64 = r.get(6)?;
        let mut cid = staged_opt_blob_16(r, 8)?;
        remap_msg_target(
            &mut cid,
            &mut ch_idx,
            None,
            rid,
            contact_id_map,
            channel_remap,
        );
        if ins_rx.execute(params![
            &target_id[..],
            &mid[..],
            &emoji,
            &sender,
            &mhash,
            &raw_text,
            received_at,
            ch_idx.map(i64::from),
            cid.as_ref().map(|b| &b[..]),
            &rid[..]
        ])? > 0
        {
            affected_messages.insert(mid);
            rx_ins += 1;
        } else {
            rx_skip += 1;
        }
        Ok(())
    })?;
    ctx.result
        .record(BackupModelKind::Reactions, rx_ins, 0, rx_skip, rx_drop);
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
    let mut q_rx =
        tx.prepare("SELECT emoji, received_at FROM main.reactions WHERE message_id = ?1;")?;
    let mut upd = tx.prepare(
        "UPDATE main.messages SET heard_repeats = ?2, reaction_summary = ?3 WHERE id = ?1;",
    )?;
    for mid in affected {
        check_cancel(cancel)?;
        let rep_count: i64 = q_rep.query_row([&mid[..]], |r| r.get(0))?;
        let mut pairs: Vec<(String, f64)> = Vec::new();
        let mut rows = q_rx.query([&mid[..]])?;
        while let Some(r) = rows.next()? {
            pairs.push((r.get(0)?, r.get(1)?));
        }
        drop(rows);
        upd.execute(params![
            &mid[..],
            rep_count,
            format_reaction_summary(pairs.iter().map(|(e, t)| (e.as_str(), *t)))
        ])?;
    }
    Ok(())
}

fn reconcile_last_message_dates(
    tx: &Transaction<'_>,
    contact_max_dates: &HashMap<UuidBytes, f64>,
    channel_max_dates: &HashMap<(UuidBytes, u8), f64>,
    room_max_dates: &HashMap<UuidBytes, f64>,
) -> Result<(), BackupError> {
    if !contact_max_dates.is_empty() {
        let mut upd = tx.prepare("UPDATE main.contacts SET last_message_date = ?2 WHERE id = ?1 AND (last_message_date IS NULL OR last_message_date < ?2);")?;
        for (cid, dt) in contact_max_dates {
            upd.execute(params![&cid[..], dt])?;
        }
    }
    if !channel_max_dates.is_empty() {
        let mut upd = tx.prepare("UPDATE main.channels SET last_message_date = ?3 WHERE radio_id = ?1 AND channel_index = ?2 AND (last_message_date IS NULL OR last_message_date < ?3);")?;
        for ((rid, ch_idx), dt) in channel_max_dates {
            upd.execute(params![&rid[..], i64::from(*ch_idx), dt])?;
        }
    }
    if !room_max_dates.is_empty() {
        let mut upd = tx.prepare("UPDATE main.remote_node_sessions SET last_message_date = ?2 WHERE id = ?1 AND (last_message_date IS NULL OR last_message_date < ?2);")?;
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
    channel_remap: &HashMap<(UuidBytes, u8), u8>,
    dropped_channels: &HashSet<(UuidBytes, u8)>,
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
        "INSERT OR IGNORE INTO main.message_repeats ({MESSAGE_REPEAT_SELECT_COLS}) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8);"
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
                skipped.created_at,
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

    let (mut rep_ins, mut rep_skip) = (0usize, 0usize);
    let mut rep_ids = IdResolver::with_owner(tx, "message_repeats", "message_id")?;
    let mut exists_matching_repeat = tx.prepare(
        "SELECT EXISTS(
             SELECT 1 FROM main.message_repeats
             WHERE message_id = ?1 AND received_at = ?2 AND path_nodes = ?3 AND path_length = ?4
         );",
    )?;
    let sel_rep_sql = format!(
        "SELECT {MESSAGE_REPEAT_SELECT_COLS} FROM staging.message_repeats ORDER BY rowid ASC;"
    );
    for_each_row(tx, &sel_rep_sql, [], |r| {
        ctx.check_cancel()?;
        let (id, mid) = (
            staged_blob_16(r, 0)?,
            remap_id(&msg_out.message_id_map, staged_blob_16(r, 1)?),
        );
        let (received_at, path_nodes): (f64, Vec<u8>) = (r.get(2)?, r.get(3)?);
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
                if exists_matching_repeat
                    .query_row(params![&mid[..], received_at, &path_nodes, path_len], |x| {
                        x.get::<_, bool>(0)
                    })?
                {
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
            received_at,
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
        0,
    );
    commit_reactions_and_recompute(
        tx,
        ctx,
        contact_id_map,
        channel_remap,
        dropped_channels,
        msg_out,
        &mut affected_messages,
    )
}

type DatagramBucketKey = (UuidBytes, u8, u16, Vec<u8>);
type DatagramBuckets = HashMap<DatagramBucketKey, Vec<(u32, UuidBytes)>>;

fn rewrite_dm_dedup_key(key: &str, old_id: &UuidBytes, new_id: &UuidBytes) -> String {
    let old_prefix = format!("dm-{}-", format_uuid_upper(old_id));
    if let Some(rest) = key.strip_prefix(&old_prefix) {
        return format!("dm-{}-{rest}", format_uuid_upper(new_id));
    }
    key.to_owned()
}

fn rewrite_channel_dedup_key(key: &str, old_idx: u8, new_idx: u8) -> String {
    let old_prefix = format!("ch-{old_idx}-");
    if let Some(rest) = key.strip_prefix(&old_prefix) {
        return format!("ch-{new_idx}-{rest}");
    }
    key.to_owned()
}

fn load_local_null_dedup_incoming(
    tx: &Transaction<'_>,
) -> Result<HashMap<(UuidBytes, String), UuidBytes>, BackupError> {
    let mut incoming_by_key = HashMap::new();
    for_each_row(
        tx,
        "SELECT id, radio_id, contact_id, channel_index, sender_node_name, timestamp, text
         FROM main.messages
         WHERE direction_raw_value != 1 AND deduplication_key IS NULL;",
        [],
        |r| {
            let (id, rid) = (main_blob_16(r, 0)?, main_blob_16(r, 1)?);
            let dk = content_based_dedup_key(
                main_opt_blob_16(r, 2)?.map(ContactId).as_ref(),
                r.get::<_, Option<i64>>(3)?.map(|v| v as u8),
                r.get::<_, Option<String>>(4)?.as_deref(),
                clamp_u32(r.get(5)?),
                &r.get::<_, String>(6)?,
            );
            incoming_by_key
                .entry((rid, dk))
                .and_modify(|cur: &mut UuidBytes| *cur = (*cur).min(id))
                .or_insert(id);
            Ok(())
        },
    )?;
    Ok(incoming_by_key)
}

fn load_stored_datagrams(
    tx: &Transaction<'_>,
    radio_id: &UuidBytes,
    ch_idx: u8,
) -> Result<DatagramBuckets, BackupError> {
    let mut buckets = DatagramBuckets::new();
    for_each_row(
        tx,
        "SELECT id, text, timestamp, sender_timestamp, sender_node_name, transport_raw_value FROM main.messages WHERE radio_id = ?1 AND channel_index = ?2 AND direction_raw_value = 0 AND transport_raw_value != 0;",
        params![&radio_id[..], i64::from(ch_idx)],
        |r| {
            let id = main_blob_16(r, 0)?;
            let (text, ts, sts): (String, u32, Option<u32>) = (
                r.get(1)?,
                clamp_u32(r.get(2)?),
                r.get::<_, Option<i64>>(3)?.map(clamp_u32),
            );
            let transport = MessageTransport::from_i64(r.get(5)?);
            if let Some((dt, blob)) = classify_channel_datagram_for_transport(
                transport,
                &text,
                ts,
                sts,
                r.get::<_, Option<String>>(4)?.as_deref(),
            ) {
                buckets
                    .entry((*radio_id, ch_idx, dt, blob))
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
    session_id_map: &HashMap<UuidBytes, UuidBytes>,
    all_session_ids: &HashSet<UuidBytes>,
) -> Result<HashMap<UuidBytes, f64>, BackupError> {
    let mut replay_stmt = tx.prepare(ROOM_MESSAGE_REPLAY_SQL)?;
    let mut rm_ids = IdResolver::with_owner(tx, "room_messages", "session_id")?;
    let ins_sql = format!(
        "INSERT OR IGNORE INTO main.room_messages ({ROOM_MESSAGE_SELECT_COLS})
         SELECT ?3, ?2, author_key_prefix, author_name, text, timestamp, created_at, is_from_self, deduplication_key, status_raw_value, ack_code, round_trip_time, retry_attempt, max_retry_attempts, failure_seen
         FROM staging.room_messages WHERE rowid = ?1;"
    );
    let mut ins = tx.prepare(&ins_sql)?;

    let (mut inserted, mut skipped) = (0usize, 0usize);
    let mut room_max_dates = HashMap::new();
    for_each_row(
        tx,
        "SELECT rowid, id, session_id, created_at, deduplication_key, timestamp, author_key_prefix, text FROM staging.room_messages ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, id, sid, created_at, dedup_key, ts, author_prefix, text): (
                i64,
                UuidBytes,
                UuidBytes,
                f64,
                String,
                u32,
                Vec<u8>,
                String,
            ) = (
                r.get(0)?,
                staged_blob_16(r, 1)?,
                remap_id(session_id_map, staged_blob_16(r, 2)?),
                r.get(3)?,
                r.get(4)?,
                r.get(5)?,
                r.get(6)?,
                r.get(7)?,
            );
            if !all_session_ids.contains(&sid) {
                skipped += 1;
                return Ok(());
            }
            let mut is_replay = false;
            {
                let mut rows = replay_stmt.query(params![&sid[..], &dedup_key])?;
                while let Some(existing) = rows.next()? {
                    let ex_ts: u32 = existing.get(0)?;
                    let ex_prefix: Vec<u8> = existing.get(1)?;
                    let ex_text: String = existing.get(2)?;
                    if ex_ts == ts
                        && ex_prefix == author_prefix
                        && ex_text.as_bytes() == text.as_bytes()
                    {
                        is_replay = true;
                        break;
                    }
                }
            }
            if is_replay {
                skipped += 1;
                return Ok(());
            }
            let target_id = match rm_ids.resolve_owned(id, sid)? {
                OwnedIdResolution::SameOwner => {
                    skipped += 1;
                    return Ok(());
                }
                OwnedIdResolution::Use(resolved) => resolved,
            };
            if ins.execute(params![rowid, &sid[..], &target_id[..]])? == 0 {
                skipped += 1;
                return Ok(());
            }
            bump_max_date(&mut room_max_dates, sid, created_at);
            inserted += 1;
            Ok(())
        },
    )?;
    ctx.result
        .record(BackupModelKind::RoomMessages, inserted, 0, skipped, 0);
    Ok(room_max_dates)
}

fn commit_saved_trace_paths(
    tx: &Transaction<'_>,
    ctx: &mut CommitCtx<'_>,
) -> Result<(), BackupError> {
    let mut find_existing_path = tx.prepare(
        "SELECT id FROM main.saved_trace_paths WHERE radio_id = ?1 AND path_bytes = ?2 AND hash_size = ?3 LIMIT 1;",
    )?;
    let mut path_ids = IdResolver::new(tx, "saved_trace_paths")?;
    let mut run_ids = IdResolver::with_owner(tx, "trace_path_runs", "saved_path_id")?;
    let mut exists_matching_run = tx.prepare(
        "SELECT EXISTS(
             SELECT 1 FROM main.trace_path_runs r
             JOIN staging.trace_path_runs s ON s.rowid = ?1
             WHERE r.saved_path_id = ?2
               AND r.date = s.date
               AND r.success = s.success
               AND r.round_trip_ms = s.round_trip_ms
               AND r.hops_data = s.hops_data
               AND r.end_snr IS s.end_snr
         );",
    )?;
    let mut sel_runs = tx.prepare(
        "SELECT rowid, id FROM staging.trace_path_runs WHERE saved_path_id = ?1 ORDER BY rowid ASC;",
    )?;
    let mut ins_path = tx.prepare("INSERT INTO main.saved_trace_paths (id, radio_id, name, path_bytes, hash_size, created_date) SELECT ?3, ?2, name, path_bytes, hash_size, created_date FROM staging.saved_trace_paths WHERE rowid = ?1;")?;
    let mut ins_run = tx.prepare("INSERT OR IGNORE INTO main.trace_path_runs (id, saved_path_id, date, success, round_trip_ms, hops_data, end_snr) SELECT ?3, ?2, date, success, round_trip_ms, hops_data, end_snr FROM staging.trace_path_runs WHERE rowid = ?1;")?;

    let (mut inserted, mut merged, mut skipped) = (0usize, 0usize, 0usize);
    for_each_row(
        tx,
        "SELECT rowid, id, radio_id, path_bytes, hash_size FROM staging.saved_trace_paths ORDER BY rowid ASC;",
        [],
        |r| {
            ctx.check_cancel()?;
            let (rowid, id) = (r.get::<_, i64>(0)?, staged_blob_16(r, 1)?);
            let Some(rid) = ctx.resolve_radio(staged_blob_16(r, 2)?) else {
                skipped += 1;
                return Ok(());
            };
            let (path_bytes, hash_size): (Vec<u8>, i64) = (r.get(3)?, r.get(4)?);
            let existing = find_existing_path
                .query_row(params![&rid[..], &path_bytes, hash_size], |x| {
                    crate::db::blob_uuid(x, 0)
                })
                .optional()?;
            let (target_path_id, is_existing) = match existing {
                Some(eid) => (eid, true),
                None => {
                    let target_id = path_ids.fresh(id)?;
                    ins_path.execute(params![rowid, &rid[..], &target_id[..]])?;
                    inserted += 1;
                    (target_id, false)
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
                if appended {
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
        "INSERT INTO main.blocked_channel_senders (id, name, radio_id, date_blocked)
         SELECT ?3, name, ?2, date_blocked FROM staging.blocked_channel_senders WHERE rowid = ?1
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
    let mut snap_ids = IdResolver::with_owner(tx, "node_status_snapshots", "self_radio_id")?;
    let mut find_by_ts = tx.prepare(
        "SELECT timestamp FROM main.node_status_snapshots WHERE timestamp BETWEEN ?1 AND ?2 AND node_public_key = ?3 AND self_radio_id IS ?4;",
    )?;
    let mut find_extreme = tx.prepare(
        "SELECT timestamp FROM main.node_status_snapshots WHERE node_public_key = ?1 AND self_radio_id IS ?2;",
    )?;
    let ins_sql = format!(
        "INSERT INTO main.node_status_snapshots ({SNAPSHOT_SELECT_COLS}) SELECT ?3, timestamp, node_public_key, ?2, battery_millivolts, last_snr, last_rssi, noise_floor, uptime_seconds, rx_airtime_seconds, packets_sent, packets_received, receive_errors, sent_direct, sent_flood, received_direct, received_flood, direct_duplicates, flood_duplicates, posted_count, post_push_count, neighbor_snapshots_json, telemetry_entries_json, latitude, longitude, altitude FROM staging.node_status_snapshots WHERE rowid = ?1;"
    );
    let mut ins = tx.prepare(&ins_sql)?;

    let (mut inserted, mut total) = (0usize, 0usize);
    for_each_row(
        tx,
        "SELECT rowid, id, timestamp, node_public_key, self_radio_id FROM staging.node_status_snapshots ORDER BY rowid ASC;",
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
            let ts: f64 = r.get(2)?;
            let pk: Vec<u8> = r.get(3)?;
            let ts_key = node_status_snapshot_key(ts);
            let owner_param = owner.as_ref().map(|b| &b[..]);
            let has_ts_match = |mut rows: rusqlite::Rows<'_>| -> Result<bool, BackupError> {
                while let Some(existing) = rows.next()? {
                    if node_status_snapshot_key(existing.get(0)?) == ts_key {
                        return Ok(true);
                    }
                }
                Ok(false)
            };
            let duplicate = if ts.is_finite() && ts.abs() <= 1e15 {
                let lo = (ts_key as f64 - 1.0) / 1000.0;
                let hi = (ts_key as f64 + 1.0) / 1000.0;
                has_ts_match(find_by_ts.query(params![lo, hi, &pk, owner_param])?)?
            } else {
                has_ts_match(find_extreme.query(params![&pk, owner_param])?)?
            };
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
        last_heard: f64,
        lat: f64,
        lon: f64,
        out_path_length: u8,
        out_path: Vec<u8>,
    }

    let mut best_new_by_key: HashMap<(UuidBytes, Vec<u8>), StagedDiscovered> = HashMap::new();
    let mut skipped = 0usize;
    for_each_row(
        tx,
        "SELECT rowid, radio_id, public_key, name, last_heard, latitude, longitude, out_path_length, out_path FROM staging.discovered_nodes ORDER BY rowid ASC;",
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
            let last_heard: f64 = r.get(4)?;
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
                last_heard,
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
                    if last_heard.total_cmp(&e.get().last_heard).is_gt() {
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
        "SELECT radio_id, public_key FROM main.discovered_nodes;",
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
        "INSERT INTO main.discovered_nodes ({DISCOVERED_NODE_SELECT_COLS}) SELECT ?1, ?2, public_key, ?3, type_raw_value, last_heard, last_advert_timestamp, ?4, ?5, ?6, ?7, inbound_hop_count, inbound_hop_advert_timestamp FROM staging.discovered_nodes WHERE rowid = ?8;"
    );
    let mut ins = tx.prepare(&ins_sql)?;
    let (mut inserted, mut dropped) = (0usize, 0usize);
    for (rid, mut items) in new_by_radio {
        let room =
            MAX_DISCOVERED_NODES.saturating_sub(committed_by_radio.get(&rid).copied().unwrap_or(0));
        items.sort_by(|a, b| {
            b.last_heard
                .total_cmp(&a.last_heard)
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
