use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppEngineError, AppRes, Cx, Fx, Lq, OpError};
use crate::radio_link::CommandHandle;
use crate::remote_admin::{ActiveRemoteAdminOp, emit_admin_abort};
use crate::remote_cli::{ActiveCliExchange, CliRequestId, PeerCliQueue, emit_cli_done};
use crate::remote_login::{ActiveLoginOp, emit_login_done};
use crate::secret_store::RemoteOpId;
use crate::types::{EngineClock, EngineEffect, IdentityReceiptFailure, SecretString};
use crate::watchlist::{WatchlistRunState, WatchlistStage, fail_locked_watchlist_repeaters};
use crate::watchlist_directory::WatchlistFailureKind;
use mc1_codecs::{MonotonicMillis, PublicKey, RadioId};
use mc1_store::backup::dto::{ContactDto, RemoteNodeSessionDto};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::mc1_log;
use mc1_store::store::rooms::{REMOTE_NODE_ROLE_SENSOR, ROOM_PERMISSION_GUEST};
use std::collections::BTreeMap;
use tracing::Level;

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
    pub(crate) fn save_secret(&self, public_key: PublicKey, secret: &SecretString) {
        if let Err(err) = self.secret_store.save_secret(public_key, secret) {
            mc1_log!(Level::WARN, "failed to persist remote secret", pub error = ?err);
        }
    }

    pub(crate) fn delete_secret(&self, public_key: PublicKey) {
        if let Err(err) = self.secret_store.delete_secret(public_key) {
            mc1_log!(Level::WARN, "failed to delete remote secret", pub error = ?err);
        }
    }

    pub(crate) fn require_ready_radio_id(&self) -> Result<RadioId, OpError> {
        let a = self
            .active
            .as_ref()
            .filter(|a| matches!(a.lifecycle, ConnectionLifecycle::Ready))
            .ok_or(OpError::NotConnected)?;
        a.radio_id.ok_or(OpError::NotConnected)
    }

    pub(crate) fn require_cli_ready(&self, radio_id: RadioId) -> AppRes<Result<(), OpError>> {
        if self.store.is_radio_erase_pending(radio_id.0)?
            || !self.active.as_ref().is_some_and(|a| a.link.auto_fetch())
        {
            return Ok(Err(OpError::Cancelled));
        }
        Ok(Ok(()))
    }

    pub(crate) fn require_active_session(
        &self,
        session_id: UuidBytes,
    ) -> Result<(RadioId, RemoteNodeSessionDto), LookupFailure> {
        let rid = self.require_ready_radio_id().map_err(LookupFailure::Op)?;
        let s = self
            .store
            .fetch_remote_node_session_by_id(session_id)
            .map_err(|e| LookupFailure::Fatal(AppEngineError::Storage(e)))?
            .filter(|s| s.radio_id == rid.0)
            .ok_or(LookupFailure::Op(OpError::SessionNotFound))?;
        Ok((rid, s))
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
        let Some(a) = self.active.as_mut() else {
            return;
        };
        sq.extend(a.link.cancel(handle, clock.monotonic));
    }

    pub(crate) fn handle_device_locked(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        let in_switchover = self
            .active
            .as_ref()
            .is_some_and(|a| matches!(a.lifecycle, ConnectionLifecycle::Switchover(_)));
        let had_node_config_import = self.is_node_config_import_running();
        let mut cancelled_quiet = false;
        self.with_sq(clock, fx, |this, cx| {
            let logins = this.drain_logins(|_| true);
            this.abort_login_list(logins, OpError::DeviceLocked, true, cx)?;
            this.cancel_secret_cli_ops_on_lock(cx)?;
            if this.active.as_ref().is_some_and(|a| {
                matches!(
                    a.watchlist,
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
            if in_switchover {
                if had_node_config_import {
                    this.abort_node_config_ops(OpError::DeviceLocked, cx.fx);
                }
                cancelled_quiet =
                    this.cancel_waiting_quiet_switchover(had_node_config_import, true, cx)?;
            }
            Ok(())
        })?;
        if in_switchover && !cancelled_quiet {
            if !had_node_config_import {
                fx.push(EngineEffect::Push(
                    crate::types::PushEvent::IdentityImportFailed(
                        IdentityReceiptFailure::IdentityImportFailed,
                    ),
                ));
            }
            self.teardown_active_connection(true, false, fx)?;
        }
        Ok(())
    }

    pub(crate) fn drain_logins(
        &mut self,
        pred: impl Fn(&ActiveLoginOp) -> bool,
    ) -> Vec<ActiveLoginOp> {
        let Some(a) = self.active.as_mut() else {
            return Vec::new();
        };
        let ids: Vec<_> = a
            .remote_ops
            .active_logins
            .iter()
            .filter_map(|(&id, op)| pred(op).then_some(id))
            .collect();
        ids.into_iter()
            .filter_map(|id| a.remote_ops.active_logins.remove(&id))
            .collect()
    }

    pub(crate) fn purge_matching_logins(
        &mut self,
        session_id: UuidBytes,
        reason: OpError,
        disconnect_sensor: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let logins = self.drain_logins(|op| op.meta.session_id == session_id);
        self.abort_login_list(logins, reason, disconnect_sensor, cx)
    }

    pub(crate) fn mark_sensor_disconnected(
        &mut self,
        session_id: UuidBytes,
        fx: &mut Fx,
    ) -> AppRes {
        let perm = self
            .store
            .fetch_remote_node_session_by_id(session_id)?
            .map_or(ROOM_PERMISSION_GUEST, |s| s.permission_level);
        self.mark_session_disconnected(session_id);
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::RemoteSessionUpdated {
                session_id,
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
            let (handle, op_id, session_id, is_sensor) = (
                login.active_session_handle(),
                login.meta.op_id,
                login.meta.session_id,
                login.meta.role == REMOTE_NODE_ROLE_SENSOR,
            );
            drop(login);
            if let (Some(out), Some(h)) = (collected.as_deref_mut(), handle) {
                out.push(h);
            }
            if disconnect_sensor && is_sensor {
                self.mark_sensor_disconnected(session_id, fx)?;
            }
            emit_login_done(fx, op_id, Some(session_id), Err(reason.clone()))?;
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
        let Some(a) = self.active.as_mut() else {
            return Ok((None, Vec::new()));
        };
        a.remote_ops.clear_all_peer_cli_state();
        let radio_id = a.radio_id;
        let logins: Vec<_> = std::mem::take(&mut a.remote_ops.active_logins)
            .into_values()
            .collect();
        let cli_queues = std::mem::take(&mut a.remote_ops.cli);
        let admins: Vec<_> = std::mem::take(&mut a.remote_ops.active_admins)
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
                let _ = emit_cli_done(fx, op.op_id, op.public_key, Err(reason.clone()));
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
                mc1_store::store::messages::MESSAGE_STATUS_FAILED,
                None,
                None,
            );
        }
        Ok(())
    }

    pub(crate) fn remove_remote_node_session_internal(
        &mut self,
        session_id: UuidBytes,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(existing) = self.store.fetch_remote_node_session_by_id(session_id)? else {
            return Ok(());
        };
        let target_pk = existing
            .public_key
            .as_slice()
            .try_into()
            .ok()
            .map(PublicKey);
        if let Some(a) = self.active.as_mut()
            && let Some(pk) = target_pk
        {
            let p6: [u8; 6] = pk.0[..6].try_into().unwrap_or([0u8; 6]);
            a.remote_ops.clear_peer_cli_state(p6);
        }
        self.mark_session_disconnected(session_id);
        self.purge_matching_logins(session_id, OpError::Cancelled, false, cx)?;
        self.on_room_session_removed(session_id, cx)?;
        self.on_watchlist_session_removed(session_id, target_pk, cx)?;
        if let Some(orphaned_pk) = self.store.delete_remote_node_session(session_id)?
            && let Ok(pk_bytes) = <[u8; 32]>::try_from(orphaned_pk.as_slice())
        {
            self.delete_secret(PublicKey(pk_bytes));
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::RemoteSessionRemoved { session_id },
        ));
        Ok(())
    }

    pub(crate) fn fire_due_remote_ops_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        self.with_sq(clock, fx, |this, cx| this.fire_due_cli_timers(cx))
    }
}
