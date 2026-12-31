use crate::engine::{AppEngine, SessionLifecycle};
use crate::error::{AppEngineError, AppRes, Cx, Fx, Lq, OpError};
use crate::radio_link::CommandHandle;
use crate::remote_admin::{ActiveRemoteAdminOp, emit_admin_abort};
use crate::remote_cli::{ActiveCliExchange, CliRequestId, PeerCliQueue, emit_cli_error};
use crate::remote_login::{ActiveLoginOp, emit_login_done};
use crate::secret_store::{RemoteOpId, SecretScope, SecretStoreError};
use crate::types::{EngineClock, EngineEffect, IdentityReceiptFailure, SecretString};
use crate::watchlist::WatchlistFailureKind;
use crate::watchlist::{WatchlistRunState, WatchlistStage, fail_locked_watchlist_repeaters};
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId};
use mc1_store::OrphanedSecret;
use mc1_store::backup::dto::{ContactDto, RemoteAdminTargetDto, RoomMembershipDto};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::mc1_log;
use mc1_store::store::rooms::{REMOTE_NODE_ROLE_SENSOR, ROOM_PERMISSION_GUEST};
use mc1_store::store::sync_meta::PendingSecretOpKind;
use std::collections::{BTreeMap, BTreeSet};
use tracing::Level;
use zeroize::Zeroize;

pub(crate) enum LookupFailure {
    Op(OpError),
    Fatal(AppEngineError),
}

impl LookupFailure {
    pub(crate) fn handle(self, on_op: impl FnOnce(OpError)) -> AppRes {
        match self {
            Self::Op(err) => {
                on_op(err);
                Ok(())
            }
            Self::Fatal(err) => Err(err),
        }
    }
}

#[derive(Default)]
pub(crate) struct RemoteOpsState {
    pub(crate) active_logins: BTreeMap<RemoteOpId, ActiveLoginOp>,
    pub(crate) cli: BTreeMap<[u8; 6], PeerCliQueue>,
    pub(crate) cli_peer_tagged: BTreeMap<[u8; 6], bool>,
    pub(crate) active_admins: BTreeMap<RemoteOpId, ActiveRemoteAdminOp>,
    pub(crate) next_binary_tag: u32,
    pub(crate) next_cli_request_id: u64,
}

impl RemoteOpsState {
    pub(crate) fn next_tag(&mut self) -> u32 {
        self.next_binary_tag = self.next_binary_tag.wrapping_add(1).max(1);
        self.next_binary_tag
    }

    pub(crate) fn next_cli_request_id(&mut self) -> CliRequestId {
        self.next_cli_request_id = self.next_cli_request_id.wrapping_add(1).max(1);
        CliRequestId(self.next_cli_request_id)
    }

    pub(crate) fn clear_peer_cli_state(&mut self, prefix6: [u8; 6]) {
        self.cli_peer_tagged.remove(&prefix6);
    }

    pub(crate) fn clear_all_peer_cli_state(&mut self) {
        self.cli_peer_tagged.clear();
    }

    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        self.cli
            .values()
            .filter_map(|q| q.active.as_ref().and_then(ActiveCliExchange::next_deadline))
            .min()
    }
}

impl AppEngine {
    fn secret_op_timestamp_ms(&self) -> i64 {
        i64::from(self.last_clock_unix_secs).saturating_mul(1_000)
    }

    fn flush_pending_secret_ops_inner(&self) -> bool {
        let rows = match self.store.fetch_pending_secret_ops() {
            Ok(rows) => rows,
            Err(err) => {
                mc1_log!(Level::WARN, "failed to fetch pending secret ops", pub error = %err);
                return false;
            }
        };
        for row in rows {
            let pk = PublicKey(row.public_key);
            let res = match row.op_kind {
                PendingSecretOpKind::Save => {
                    let Some(bytes) = row.secret_utf8 else {
                        let _ = self.store.delete_pending_secret_op(row.id);
                        continue;
                    };
                    match String::from_utf8(bytes) {
                        Ok(s) => {
                            let secret = SecretString::new(s);
                            self.secret_store.save_secret(row.scope, pk, &secret)
                        }
                        Err(err) => {
                            let mut raw = err.into_bytes();
                            raw.zeroize();
                            let _ = self.store.delete_pending_secret_op(row.id);
                            continue;
                        }
                    }
                }
                PendingSecretOpKind::Delete => self.secret_store.delete_secret(row.scope, pk),
            };
            match res {
                Ok(()) => {
                    if let Err(err) = self.store.delete_pending_secret_op(row.id) {
                        mc1_log!(
                            Level::WARN,
                            "failed to delete drained pending secret op",
                            pub error = %err
                        );
                        return false;
                    }
                }
                Err(SecretStoreError::DeviceLocked) => return false,
                Err(err) => {
                    mc1_log!(Level::WARN, "failed to replay pending secret op", pub error = ?err);
                    return false;
                }
            }
        }
        true
    }

    pub(crate) fn flush_pending_secret_ops(&mut self) {
        if self.secret_store.manages_pending_secret_outbox() {
            self.secret_store.schedule_outbox_flush();
            return;
        }
        let _ = self.flush_pending_secret_ops_inner();
    }

    pub(crate) fn save_secret(
        &self,
        scope: SecretScope,
        public_key: PublicKey,
        secret: &SecretString,
    ) {
        if self.secret_store.manages_pending_secret_outbox() {
            match self.secret_store.save_secret(scope, public_key, secret) {
                Ok(()) => {}
                Err(SecretStoreError::DeviceLocked) => {
                    if let Err(err) = self.store.enqueue_pending_secret_op(
                        PendingSecretOpKind::Save,
                        scope,
                        &public_key.0,
                        Some(secret.as_str().as_bytes()),
                        self.secret_op_timestamp_ms(),
                    ) {
                        mc1_log!(Level::WARN, "failed to enqueue locked secret save", pub error = %err);
                    }
                }
                Err(err) => {
                    mc1_log!(Level::WARN, "failed to persist remote secret", pub error = ?err);
                }
            }
            return;
        }
        let drained = self.flush_pending_secret_ops_inner();
        if !drained {
            if let Err(err) = self.store.enqueue_pending_secret_op(
                PendingSecretOpKind::Save,
                scope,
                &public_key.0,
                Some(secret.as_str().as_bytes()),
                self.secret_op_timestamp_ms(),
            ) {
                mc1_log!(Level::WARN, "failed to enqueue pending secret save", pub error = %err);
            }
            return;
        }
        match self.secret_store.save_secret(scope, public_key, secret) {
            Ok(()) => {}
            Err(SecretStoreError::DeviceLocked) => {
                if let Err(err) = self.store.enqueue_pending_secret_op(
                    PendingSecretOpKind::Save,
                    scope,
                    &public_key.0,
                    Some(secret.as_str().as_bytes()),
                    self.secret_op_timestamp_ms(),
                ) {
                    mc1_log!(Level::WARN, "failed to enqueue locked secret save", pub error = %err);
                }
            }
            Err(err) => {
                mc1_log!(Level::WARN, "failed to persist remote secret", pub error = ?err);
            }
        }
    }

    pub(crate) fn delete_secret(&self, scope: SecretScope, public_key: PublicKey) {
        if self.secret_store.manages_pending_secret_outbox() {
            match self.secret_store.delete_secret(scope, public_key) {
                Ok(()) => {}
                Err(SecretStoreError::DeviceLocked) => {
                    if let Err(err) = self.store.enqueue_pending_secret_op(
                        PendingSecretOpKind::Delete,
                        scope,
                        &public_key.0,
                        None,
                        self.secret_op_timestamp_ms(),
                    ) {
                        mc1_log!(Level::WARN, "failed to enqueue locked secret delete", pub error = %err);
                    }
                }
                Err(err) => {
                    mc1_log!(Level::WARN, "failed to delete remote secret", pub error = ?err);
                }
            }
            return;
        }
        let drained = self.flush_pending_secret_ops_inner();
        if !drained {
            if let Err(err) = self.store.enqueue_pending_secret_op(
                PendingSecretOpKind::Delete,
                scope,
                &public_key.0,
                None,
                self.secret_op_timestamp_ms(),
            ) {
                mc1_log!(Level::WARN, "failed to enqueue pending secret delete", pub error = %err);
            }
            return;
        }
        match self.secret_store.delete_secret(scope, public_key) {
            Ok(()) => {}
            Err(SecretStoreError::DeviceLocked) => {
                if let Err(err) = self.store.enqueue_pending_secret_op(
                    PendingSecretOpKind::Delete,
                    scope,
                    &public_key.0,
                    None,
                    self.secret_op_timestamp_ms(),
                ) {
                    mc1_log!(Level::WARN, "failed to enqueue locked secret delete", pub error = %err);
                }
            }
            Err(err) => {
                mc1_log!(Level::WARN, "failed to delete remote secret", pub error = ?err);
            }
        }
    }

    pub(crate) fn delete_orphaned_secret(&self, orphan: &OrphanedSecret) {
        if let Ok(pk_bytes) = <[u8; 32]>::try_from(orphan.public_key.as_slice()) {
            self.delete_secret(orphan.scope, PublicKey(pk_bytes));
        }
    }

    pub(crate) fn delete_orphaned_secrets(&self, orphans: &[OrphanedSecret]) {
        for orphan in orphans {
            self.delete_orphaned_secret(orphan);
        }
    }

    pub(crate) fn require_ready_radio_id(&self) -> Result<RadioId, OpError> {
        self.session()
            .filter(|s| s.is_ready())
            .map(|s| s.radio_id)
            .ok_or(OpError::NotConnected)
    }

    pub(crate) fn require_cli_ready(&self, radio_id: RadioId) -> AppRes<Result<(), OpError>> {
        if self.store.is_radio_erase_pending(radio_id.0)?
            || !self
                .session_for(radio_id)
                .is_some_and(|s| s.link.auto_fetch())
        {
            return Ok(Err(OpError::Cancelled));
        }
        Ok(Ok(()))
    }

    pub(crate) fn require_active_room_membership(
        &self,
        room_membership_id: UuidBytes,
    ) -> Result<(RadioId, RoomMembershipDto), LookupFailure> {
        let rid = self.require_ready_radio_id().map_err(LookupFailure::Op)?;
        let membership = self
            .store
            .fetch_room_membership_by_id(room_membership_id)
            .map_err(|e| LookupFailure::Fatal(AppEngineError::Storage(e)))?
            .filter(|m| m.radio_id == rid.0)
            .ok_or(LookupFailure::Op(OpError::SessionNotFound))?;
        Ok((rid, membership))
    }

    pub(crate) fn require_active_remote_admin_target(
        &self,
        target_id: UuidBytes,
    ) -> Result<(RadioId, RemoteAdminTargetDto), LookupFailure> {
        let rid = self.require_ready_radio_id().map_err(LookupFailure::Op)?;
        let target = self
            .store
            .fetch_remote_admin_target_by_id(target_id)
            .map_err(|e| LookupFailure::Fatal(AppEngineError::Storage(e)))?
            .filter(|t| t.radio_id == rid.0)
            .ok_or(LookupFailure::Op(OpError::SessionNotFound))?;
        Ok((rid, target))
    }

    pub(crate) fn require_active_contact(
        &self,
        contact_id: UuidBytes,
    ) -> Result<(RadioId, ContactDto), LookupFailure> {
        let rid = self.require_ready_radio_id().map_err(LookupFailure::Op)?;
        let c = self
            .store
            .fetch_contact_without_avatar_by_id(contact_id)
            .map_err(|e| LookupFailure::Fatal(AppEngineError::Storage(e)))?
            .filter(|c| c.radio_id == rid.0)
            .ok_or(LookupFailure::Op(OpError::ContactNotFound))?;
        Ok((rid, c))
    }

    pub(crate) fn cancel_session_handle_into(
        &mut self,
        handle: CommandHandle,
        clock: EngineClock,
        sq: &mut Lq,
    ) {
        let Some((_, link)) = self.active_link_mut() else {
            return;
        };
        sq.extend(link.cancel(handle, clock));
    }

    pub(crate) fn handle_device_locked(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        let in_switchover = self
            .session()
            .is_some_and(|s| matches!(s.lifecycle, SessionLifecycle::Switchover(_)));
        let had_node_config_import = self.is_node_config_import_running();
        self.with_sq(clock, fx, |this, cx| {
            let logins = this.drain_logins(|_| true);
            this.abort_login_list(logins, OpError::DeviceLocked, true, cx)?;
            this.cancel_secret_cli_ops_on_lock(cx)?;
            if this.session().is_some_and(|s| {
                matches!(
                    s.watchlist,
                    WatchlistRunState::Running(_, WatchlistStage::LoggingIn(_))
                )
            }) && let Some(mut run) = this.cancel_active_watchlist_state(cx.clock, cx.sq)
            {
                let rid = run.progress.radio_id;
                fail_locked_watchlist_repeaters(&mut run.progress, run.cid, cx.fx, |cid, fx| {
                    this.record_watchlist_failure(
                        rid,
                        cid,
                        WatchlistFailureKind::DeviceLocked,
                        cx.clock,
                        fx,
                    )
                })?;
                this.advance_watchlist_queue(run.progress, cx)?;
            }
            this.purge_radio_lane_secrets_on_lock(cx);
            this.purge_node_config_secrets_on_lock(cx);
            if in_switchover && had_node_config_import {
                this.abort_node_config_ops(OpError::DeviceLocked, cx.fx);
            }
            Ok(())
        })?;
        if in_switchover {
            if !had_node_config_import {
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::IdentityImportFailed(
                        IdentityReceiptFailure::IdentityImportFailed,
                    ),
                ));
            }
            self.teardown_active_connection(true, false, None, fx)?;
        }
        Ok(())
    }

    pub(crate) fn drain_logins(
        &mut self,
        pred: impl Fn(&ActiveLoginOp) -> bool,
    ) -> Vec<ActiveLoginOp> {
        let Some(s) = self.session_mut() else {
            return Vec::new();
        };
        let ids: Vec<_> = s
            .remote_ops
            .active_logins
            .iter()
            .filter_map(|(&id, op)| pred(op).then_some(id))
            .collect();
        ids.into_iter()
            .filter_map(|id| s.remote_ops.active_logins.remove(&id))
            .collect()
    }

    pub(crate) fn purge_matching_logins(
        &mut self,
        scope: SecretScope,
        record_id: UuidBytes,
        reason: OpError,
        disconnect_sensor: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let logins =
            self.drain_logins(|op| op.meta.scope == scope && op.meta.record_id == record_id);
        self.abort_login_list(logins, reason, disconnect_sensor, cx)
    }

    pub(crate) fn mark_sensor_disconnected(
        &mut self,
        radio_id: RadioId,
        target_id: UuidBytes,
        fx: &mut Fx,
    ) -> AppRes {
        let perm = self
            .store
            .fetch_remote_admin_target_by_id(target_id)?
            .map_or(ROOM_PERMISSION_GUEST, |t| t.permission_level);
        self.mark_remote_admin_target_disconnected(radio_id, target_id);
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::RemoteAdminTargetUpdated {
                target_id,
                is_connected: false,
                permission_level: perm,
            },
        ));
        Ok(())
    }

    fn abort_login_entries(
        &mut self,
        logins: Vec<ActiveLoginOp>,
        reason: OpError,
        disconnect_sensor: bool,
        handles: Option<&mut Vec<CommandHandle>>,
        fx: &mut Fx,
    ) -> AppRes {
        let mut collected = handles;
        for login in logins {
            let (handle, op_id, radio_id, scope, record_id, is_sensor) = (
                login.active_session_handle(),
                login.meta.op_id,
                login.meta.radio_id,
                login.meta.scope,
                login.meta.record_id,
                login.meta.scope == SecretScope::RemoteAdmin
                    && login.meta.role == REMOTE_NODE_ROLE_SENSOR,
            );
            drop(login);
            if let (Some(out), Some(h)) = (collected.as_deref_mut(), handle) {
                out.push(h);
            }
            if disconnect_sensor && is_sensor {
                self.mark_sensor_disconnected(radio_id, record_id, fx)?;
            }
            emit_login_done(fx, op_id, scope, Some(record_id), Err(reason.clone()))?;
        }
        Ok(())
    }

    pub(crate) fn abort_login_list(
        &mut self,
        logins: Vec<ActiveLoginOp>,
        reason: OpError,
        disconnect_sensor: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let mut handles = Vec::new();
        self.abort_login_entries(logins, reason, disconnect_sensor, Some(&mut handles), cx.fx)?;
        for h in handles {
            self.cancel_session_handle_into(h, cx.clock, cx.sq);
        }
        Ok(())
    }

    pub(crate) fn teardown_remote_ops(
        &mut self,
        reason: OpError,
        mut live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) -> AppRes<(Option<RadioId>, Vec<UuidBytes>)> {
        let Some(s) = self.session_mut() else {
            return Ok((None, Vec::new()));
        };
        s.remote_ops.clear_all_peer_cli_state();
        let radio_id = Some(s.radio_id);
        let logins: Vec<_> = std::mem::take(&mut s.remote_ops.active_logins)
            .into_values()
            .collect();
        let cli_queues = std::mem::take(&mut s.remote_ops.cli);
        let admins: Vec<_> = std::mem::take(&mut s.remote_ops.active_admins)
            .into_values()
            .collect();
        let mut handles = Vec::new();
        self.abort_login_entries(
            logins,
            reason.clone(),
            live_cancel.is_some(),
            Some(&mut handles),
            fx,
        )?;
        for (_, peer) in cli_queues {
            for (op, handle) in peer
                .active
                .map(|ex| {
                    let h = ex.active_session_handle();
                    (ex.op, h)
                })
                .into_iter()
                .chain(peer.queued.into_iter().map(|q| (q, None)))
            {
                handles.extend(handle);
                let _ = emit_cli_error(fx, &op, reason.clone());
            }
        }
        for admin in admins {
            handles.extend(admin.active_session_handle());
            emit_admin_abort(fx, &admin, reason.clone());
        }
        if let Some((clock, sq)) = live_cancel.as_mut() {
            for h in handles {
                self.cancel_session_handle_into(h, *clock, sq);
            }
        }
        let failed_room_sends = self.teardown_rooms(
            reason,
            live_cancel.as_mut().map(|(c, sq)| (*c, &mut **sq)),
            fx,
        );
        self.teardown_watchlist(live_cancel, fx);
        Ok((radio_id, failed_room_sends))
    }

    pub(crate) fn abort_all_remote_ops_for_switchover_or_erase(
        &mut self,
        reason: OpError,
        cx: &mut Cx,
    ) -> AppRes {
        let (_, failed_room_sends) =
            self.teardown_remote_ops(reason, Some((cx.clock, cx.sq)), cx.fx)?;
        for id in failed_room_sends {
            let _ = self.store.update_room_message_status(
                id,
                mc1_store::backup::dto::BroadcastDeliveryStatus::Failed,
                None,
                None,
            );
        }
        Ok(())
    }

    pub(crate) fn remove_room_membership_internal(
        &mut self,
        room_membership_id: UuidBytes,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(existing) = self.store.fetch_room_membership_by_id(room_membership_id)? else {
            return Ok(());
        };
        self.mark_room_membership_disconnected(RadioId(existing.radio_id), room_membership_id);
        self.purge_matching_logins(
            SecretScope::RoomMember,
            room_membership_id,
            OpError::Cancelled,
            false,
            cx,
        )?;
        self.on_room_membership_removed(room_membership_id, cx)?;
        if let Some(orphan) = self.store.delete_room_membership(room_membership_id)? {
            self.delete_orphaned_secret(&orphan);
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::RoomMembershipRemoved { room_membership_id },
        ));
        Ok(())
    }

    pub(crate) fn remove_remote_admin_target_internal(
        &mut self,
        target_id: UuidBytes,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(existing) = self.store.fetch_remote_admin_target_by_id(target_id)? else {
            return Ok(());
        };
        let target_pk = existing
            .public_key
            .as_slice()
            .try_into()
            .ok()
            .map(PublicKey);
        if let Some(s) = self.session_mut()
            && let Some(pk) = target_pk
        {
            let p6: [u8; 6] = pk.0[..6].try_into().unwrap_or([0u8; 6]);
            s.remote_ops.clear_peer_cli_state(p6);
        }
        self.mark_remote_admin_target_disconnected(RadioId(existing.radio_id), target_id);
        self.purge_matching_logins(
            SecretScope::RemoteAdmin,
            target_id,
            OpError::Cancelled,
            false,
            cx,
        )?;
        self.on_watchlist_target_removed(target_id, target_pk, cx)?;
        if let Some(orphan) = self.store.delete_remote_admin_target(target_id)? {
            self.delete_orphaned_secret(&orphan);
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::RemoteAdminTargetRemoved { target_id },
        ));
        Ok(())
    }

    pub(crate) fn remove_remote_records_for_public_keys(
        &mut self,
        radio_id: RadioId,
        public_keys: &BTreeSet<Vec<u8>>,
        cx: &mut Cx,
    ) -> AppRes {
        for m in self.store.fetch_room_memberships(radio_id.0)? {
            if public_keys.contains(&m.public_key) {
                self.remove_room_membership_internal(m.id, cx)?;
            }
        }
        for t in self.store.fetch_remote_admin_targets(radio_id.0)? {
            if public_keys.contains(&t.public_key) {
                self.remove_remote_admin_target_internal(t.id, cx)?;
            }
        }
        Ok(())
    }

    pub(crate) fn fire_due_remote_ops_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        self.with_sq(clock, fx, |this, cx| this.fire_due_cli_timers(cx))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::secret_store::SecretStore;
    use crate::types::EngineInput;
    use mc1_codecs::UnixSeconds;
    use mc1_store::db::{SqliteStore, StoragePaths};
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, Mutex};

    #[derive(Default)]
    struct LockableSecretStore {
        locked: AtomicBool,
        secrets: Mutex<BTreeMap<(SecretScope, PublicKey), String>>,
        log: Mutex<Vec<(String, SecretScope, PublicKey)>>,
    }

    impl SecretStore for LockableSecretStore {
        fn load_secret(
            &self,
            scope: SecretScope,
            public_key: PublicKey,
        ) -> Result<Option<SecretString>, SecretStoreError> {
            if self.locked.load(Ordering::SeqCst) {
                return Err(SecretStoreError::DeviceLocked);
            }
            Ok(self
                .secrets
                .lock()
                .unwrap()
                .get(&(scope, public_key))
                .cloned()
                .map(SecretString::new))
        }

        fn save_secret(
            &self,
            scope: SecretScope,
            public_key: PublicKey,
            secret: &SecretString,
        ) -> Result<(), SecretStoreError> {
            if self.locked.load(Ordering::SeqCst) {
                return Err(SecretStoreError::DeviceLocked);
            }
            self.secrets
                .lock()
                .unwrap()
                .insert((scope, public_key), secret.as_str().to_owned());
            self.log
                .lock()
                .unwrap()
                .push((format!("save:{}", secret.as_str()), scope, public_key));
            Ok(())
        }

        fn delete_secret(
            &self,
            scope: SecretScope,
            public_key: PublicKey,
        ) -> Result<(), SecretStoreError> {
            if self.locked.load(Ordering::SeqCst) {
                return Err(SecretStoreError::DeviceLocked);
            }
            self.secrets.lock().unwrap().remove(&(scope, public_key));
            self.log
                .lock()
                .unwrap()
                .push(("delete".into(), scope, public_key));
            Ok(())
        }
    }

    #[test]
    fn pending_secret_ops_preserve_fifo_across_lock_and_flush_on_unlock() {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let secrets = Arc::new(LockableSecretStore::default());
        let mut engine = AppEngine::with_secret_store(Arc::clone(&store), secrets.clone());
        let pk = PublicKey([0x44; 32]);
        engine.last_clock_unix_secs = 1_700_000_000;

        engine.save_secret(SecretScope::RoomMember, pk, &SecretString::new("old-pw"));
        secrets.locked.store(true, Ordering::SeqCst);

        engine.delete_secret(SecretScope::RoomMember, pk);
        engine.save_secret(SecretScope::RoomMember, pk, &SecretString::new("new-pw"));
        let queued = store.fetch_pending_secret_ops().unwrap();
        assert_eq!(queued.len(), 2);
        assert_eq!(queued[0].op_kind, PendingSecretOpKind::Delete);
        assert_eq!(queued[1].op_kind, PendingSecretOpKind::Save);

        secrets.locked.store(false, Ordering::SeqCst);
        let _ = engine
            .step(
                EngineInput::ProtectedDataDidBecomeAvailable,
                EngineClock {
                    monotonic: MonotonicMillis(100),
                    unix: UnixSeconds(1_700_000_010),
                },
            )
            .unwrap();
        assert!(store.fetch_pending_secret_ops().unwrap().is_empty());
        assert_eq!(
            secrets
                .load_secret(SecretScope::RoomMember, pk)
                .unwrap()
                .map(|s| s.as_str().to_owned()),
            Some("new-pw".to_owned())
        );
        let ops: Vec<String> = secrets
            .log
            .lock()
            .unwrap()
            .iter()
            .map(|(op, _, _)| op.clone())
            .collect();
        assert_eq!(ops, vec!["save:old-pw", "delete", "save:new-pw"]);
    }
}
