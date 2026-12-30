use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx, Lq};
use crate::link_dispatch::{CommandTag, LoginOwner};
use crate::link_types::{MeshRequestPriority, SessionError};
use crate::radio_link::{CommandHandle, CommandOutput, RouteRepairPolicy};
use crate::remote_admin::{lpp_points_to_snapshot_entries, status_to_metrics};
use crate::remote_login::{LoginDriverStep, LoginExchangeDriver, LoginExchangeFailure};
use crate::remote_parsers::{resolve_permission_level, validate_remote_password_length};
use crate::secret_store::{SecretScope, SecretStoreError};
use crate::types::{EngineClock, EngineEffect, SecretString};
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::backup::dto::{ContactDto, LppSensorType};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_REPEATER, ROOM_PERMISSION_ADMIN, RemoteAdminTargetPresentation,
};
use mc1_store::store::watchlist::zc_vcontact_public_key;
pub use mc1_store::store::{WatchlistFailureEntry, WatchlistFailureKind};
use meshcore::lpp::decode_lpp;
use meshcore::{Command, ContactType, InboundPacket};
use std::cmp::Ordering;
use std::collections::{BTreeSet, VecDeque};

pub const OWNER_INFO_MIN_FIRMWARE_LEVEL: u8 = 2;
pub const WATCHLIST_SELF_TELEMETRY_CHANNEL: i64 = 1;
pub const WATCHLIST_OWNER_INFO_TTL_SECS: u32 = 7 * 24 * 60 * 60;

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistRefreshScope {
    All,
    SkippingFailed,
    FailedOnly,
    Contacts(Vec<UuidBytes>),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistPartialMissing {
    Battery,
    Firmware,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistTargetOutcome {
    Succeeded,
    Partial(WatchlistPartialMissing),
    Failed(WatchlistFailureKind),
    Cancelled,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum WatchlistPhase {
    CheckingStatus,
    LoggingInDirect,
    FetchingStatus,
    FetchingFirmware,
    FetchingTelemetry,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RepeaterAclPersistence {
    PersistedAdmin,
    VolatileSharedPassword,
}

impl RepeaterAclPersistence {
    pub const fn for_session_permission(permission_level: u8) -> Self {
        if permission_level == ROOM_PERMISSION_ADMIN {
            Self::PersistedAdmin
        } else {
            Self::VolatileSharedPassword
        }
    }

    pub const fn probe_existing_session_first(self) -> bool {
        match self {
            Self::PersistedAdmin | Self::VolatileSharedPassword => true,
        }
    }
}

pub fn is_watchlist_eligible(contact: &ContactDto, self_public_key: Option<&[u8]>) -> bool {
    match contact.node_type {
        mc1_store::ContactNodeType::Repeater => true,
        mc1_store::ContactNodeType::Chat => self_public_key
            .and_then(zc_vcontact_public_key)
            .is_none_or(|vpk| contact.public_key.as_slice() != vpk.as_slice()),
        _ => false,
    }
}

pub fn watchlist_display_name(contact: &ContactDto) -> &str {
    contact
        .nickname
        .as_deref()
        .filter(|n| !n.is_empty())
        .unwrap_or(&contact.name)
}

pub fn cmp_watchlist_refresh_order(lhs: &ContactDto, rhs: &ContactDto) -> Ordering {
    let lr = lhs.node_type == mc1_store::ContactNodeType::Repeater;
    let rr = rhs.node_type == mc1_store::ContactNodeType::Repeater;
    rr.cmp(&lr)
        .then_with(|| {
            watchlist_display_name(lhs)
                .to_lowercase()
                .cmp(&watchlist_display_name(rhs).to_lowercase())
        })
        .then_with(|| lhs.id.cmp(&rhs.id))
}

pub fn select_watchlist_targets(
    contacts: Vec<ContactDto>,
    radio_id: UuidBytes,
    self_public_key: Option<&[u8]>,
    scope: WatchlistRefreshScope,
    failures: &[WatchlistFailureEntry],
) -> Vec<ContactDto> {
    let failed_ids: BTreeSet<UuidBytes> = failures.iter().map(|f| f.contact_id).collect();
    let mut targets: Vec<_> = contacts
        .into_iter()
        .filter(|c| {
            c.radio_id == radio_id
                && c.is_my_node
                && is_watchlist_eligible(c, self_public_key)
                && match &scope {
                    WatchlistRefreshScope::All => true,
                    WatchlistRefreshScope::SkippingFailed => !failed_ids.contains(&c.id),
                    WatchlistRefreshScope::FailedOnly => failed_ids.contains(&c.id),
                    WatchlistRefreshScope::Contacts(ids) => ids.contains(&c.id),
                }
        })
        .collect();
    targets.sort_by(cmp_watchlist_refresh_order);
    targets
}

use WatchlistFailureKind as F;
use WatchlistPartialMissing as Pm;
use WatchlistPhase as Ph;
use WatchlistTargetOutcome as Out;

#[derive(Default)]
pub(crate) enum WatchlistRunState {
    #[default]
    Idle,
    Running(Box<WatchlistRun>, WatchlistStage),
}

pub(crate) struct QueuedWatchlistTarget {
    pub(crate) contact_id: UuidBytes,
    pub(crate) public_key: PublicKey,
    pub(crate) is_repeater: bool,
}

pub(crate) struct WatchlistQueue {
    pub(crate) radio_id: RadioId,
    pub(crate) queue: VecDeque<QueuedWatchlistTarget>,
    pub(crate) completed_count: usize,
    pub(crate) total_count: usize,
}

impl WatchlistQueue {
    fn emit_finished(&self, fx: &mut Fx, cancelled: bool) {
        let (radio_id, completed, total) = (self.radio_id, self.completed_count, self.total_count);
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::WatchlistRefreshFinished {
                radio_id,
                cancelled,
                completed,
                total,
            },
        ));
    }

    fn emit_target(&self, fx: &mut Fx, contact_id: UuidBytes, outcome: Out) {
        let (radio_id, completed, total) = (self.radio_id, self.completed_count, self.total_count);
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::WatchlistTargetCompleted {
                radio_id,
                contact_id,
                outcome,
                completed,
                total,
            },
        ));
    }
}

pub(crate) struct WatchlistRun {
    pub(crate) progress: WatchlistQueue,
    pub(crate) cid: UuidBytes,
    pub(crate) pk: PublicKey,
    pub(crate) fw_ver: Option<String>,
    pub(crate) target_id: Option<UuidBytes>,
    pub(crate) did_login: bool,
    pub(crate) login_fw: Option<u8>,
}

pub(crate) enum WatchlistStage {
    Status {
        handle: CommandHandle,
        is_check: bool,
    },
    LoggingIn(Box<LoginExchangeDriver>),
    FetchingFirmware(CommandHandle),
    FetchingCompanionTelemetry(CommandHandle),
}

impl WatchlistRunState {
    pub(crate) fn is_running(&self) -> bool {
        matches!(self, Self::Running(..))
    }

    pub(crate) fn active_session_handle(&self) -> Option<CommandHandle> {
        let Self::Running(_, stage) = self else {
            return None;
        };
        match stage {
            WatchlistStage::Status { handle, .. }
            | WatchlistStage::FetchingFirmware(handle)
            | WatchlistStage::FetchingCompanionTelemetry(handle) => Some(*handle),
            WatchlistStage::LoggingIn(d) => d.active_session_handle(),
        }
    }
}

fn err_to_outcome(err: SessionError) -> Out {
    match err {
        SessionError::Preempted | SessionError::Cancelled => Out::Cancelled,
        SessionError::Timeout => Out::Failed(F::NoReply),
        _ => Out::Failed(F::Other),
    }
}

pub(crate) fn fail_locked_watchlist_repeaters(
    p: &mut WatchlistQueue,
    active_cid: UuidBytes,
    fx: &mut Fx,
    mut on_fail: impl FnMut(UuidBytes, &mut Fx) -> AppRes,
) -> AppRes {
    let queue = std::mem::take(&mut p.queue);
    let mut rest = VecDeque::new();
    let mut fail = |cid| -> AppRes {
        on_fail(cid, fx)?;
        p.completed_count += 1;
        p.emit_target(fx, cid, Out::Failed(F::DeviceLocked));
        Ok(())
    };
    fail(active_cid)?;
    for item in queue {
        if item.is_repeater {
            fail(item.contact_id)?;
        } else {
            rest.push_back(item);
        }
    }
    p.queue = rest;
    Ok(())
}

impl AppEngine {
    pub(crate) fn handle_start_watchlist_refresh(
        &mut self,
        scope: WatchlistRefreshScope,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Ok(rid) = self.require_ready_radio_id() else {
            return Ok(());
        };
        if self
            .active
            .as_ref()
            .is_some_and(|a| a.watchlist.is_running())
        {
            return Ok(());
        }
        let self_pk = self.active.as_ref().and_then(|a| a.public_key.map(|p| p.0));
        let failures = self.store.reconcile_watchlist_failures(rid.0)?;
        let raw = self.store.fetch_watchlist_contacts(rid.0)?;
        let selected = select_watchlist_targets(
            raw,
            rid.0,
            self_pk.as_ref().map(|k| k.as_slice()),
            scope,
            &failures,
        );
        let queue: VecDeque<_> = selected
            .into_iter()
            .filter_map(|c| {
                let pk = <[u8; 32]>::try_from(c.public_key.as_slice()).ok()?;
                let is_repeater = c.node_type == mc1_store::ContactNodeType::Repeater;
                Some(QueuedWatchlistTarget {
                    contact_id: c.id,
                    public_key: PublicKey(pk),
                    is_repeater,
                })
            })
            .collect();
        let total = queue.len();
        let p = WatchlistQueue {
            radio_id: rid,
            queue,
            completed_count: 0,
            total_count: total,
        };
        if total == 0 {
            p.emit_finished(fx, false);
            return Ok(());
        }
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::WatchlistRefreshStarted {
                radio_id: rid,
                total,
            },
        ));
        self.with_sq(clock, fx, |this, cx| this.advance_watchlist_queue(p, cx))
    }

    pub(crate) fn handle_cancel_watchlist_refresh(
        &mut self,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            this.abort_watchlist_into(cx);
            Ok(())
        })
    }

    pub(crate) fn advance_watchlist_queue(&mut self, mut p: WatchlistQueue, cx: &mut Cx) -> AppRes {
        while let Some(q) = p.queue.pop_front() {
            let live = self
                .store
                .fetch_contact_without_avatar_by_id(q.contact_id)?;
            let Some(live) = live.filter(|c| c.radio_id == p.radio_id.0 && c.is_my_node) else {
                self.clear_watchlist_failure(p.radio_id, q.contact_id, cx.fx)?;
                p.completed_count += 1;
                p.emit_target(cx.fx, q.contact_id, Out::Cancelled);
                continue;
            };
            let mut run = Box::new(WatchlistRun {
                progress: p,
                cid: q.contact_id,
                pk: q.public_key,
                fw_ver: live.my_node_firmware_version,
                target_id: None,
                did_login: false,
                login_fw: None,
            });
            if !q.is_repeater {
                return self.start_wl_mesh(run, Ph::FetchingTelemetry, cx);
            }
            let existing = self
                .store
                .fetch_remote_admin_target_by_public_key(run.progress.radio_id.0, &run.pk.0)?
                .filter(|t| t.role == REMOTE_NODE_ROLE_REPEATER && t.last_connected_date.is_some());
            if let Some(t) = existing {
                let acl_persistence =
                    RepeaterAclPersistence::for_session_permission(t.permission_level);
                run.target_id = Some(t.id);
                if acl_persistence.probe_existing_session_first() {
                    return self.start_wl_mesh(run, Ph::CheckingStatus, cx);
                }
            }
            return self.start_repeater_login(run, false, cx);
        }
        if let Some(a) = self.active.as_mut() {
            a.watchlist = WatchlistRunState::Idle;
        }
        p.emit_finished(cx.fx, false);
        Ok(())
    }

    fn start_wl_mesh(&mut self, run: Box<WatchlistRun>, phase: Ph, cx: &mut Cx) -> AppRes {
        let pk = run.pk.0;
        let (cmd, ct, on_err) = match phase {
            Ph::CheckingStatus | Ph::FetchingStatus => (
                Command::RequestStatus { public_key: pk },
                Some(ContactType::Repeater),
                Out::Failed(F::Other),
            ),
            Ph::FetchingFirmware => (
                Command::RequestOwnerInfo { public_key: pk },
                None,
                Out::Partial(Pm::Firmware),
            ),
            _ => (
                Command::RequestTelemetry { public_key: pk },
                None,
                Out::Failed(F::Other),
            ),
        };
        let (rid, cid) = (run.progress.radio_id, run.cid);
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::WatchlistPhaseChanged {
                radio_id: rid,
                contact_id: cid,
                phase,
            },
        ));
        let tag = CommandTag::WatchlistStep;
        let prio = MeshRequestPriority::Background;
        let repair = if matches!(phase, Ph::FetchingTelemetry) && self.remote_flood_fallback_enabled
        {
            RouteRepairPolicy::FallbackOnTimeout
        } else {
            RouteRepairPolicy::None
        };
        let Ok(handle) =
            self.enqueue_mesh_command_into(tag, cmd, prio, ct, repair, cx.clock, cx.sq)
        else {
            return self.finish_wl(run.progress, cid, on_err, cx);
        };
        let stage = match phase {
            Ph::CheckingStatus => WatchlistStage::Status {
                handle,
                is_check: true,
            },
            Ph::FetchingStatus => WatchlistStage::Status {
                handle,
                is_check: false,
            },
            Ph::FetchingFirmware => WatchlistStage::FetchingFirmware(handle),
            _ => WatchlistStage::FetchingCompanionTelemetry(handle),
        };
        if let Some(a) = self.active.as_mut() {
            a.watchlist = WatchlistRunState::Running(run, stage);
        }
        Ok(())
    }

    fn start_repeater_login(
        &mut self,
        mut run: Box<WatchlistRun>,
        after_status_timeout: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let (rid, cid, pk) = (run.progress.radio_id, run.cid, run.pk);
        if run.target_id.is_none() {
            let live = self.store.fetch_contact_without_avatar_by_id(cid)?;
            let (name, latitude, longitude) = live.map_or((String::new(), 0.0, 0.0), |c| {
                (c.name, c.latitude, c.longitude)
            });
            let pres = RemoteAdminTargetPresentation {
                radio_id: rid.0,
                public_key: pk.0.to_vec(),
                name,
                role: REMOTE_NODE_ROLE_REPEATER,
                latitude,
                longitude,
            };
            run.target_id = Some(self.store.reuse_or_create_remote_admin_target(&pres)?.id);
        }
        let secret = match self.secret_store.load_secret(SecretScope::RemoteAdmin, pk) {
            Ok(Some(s)) => s,
            Ok(None) => SecretString::new(""),
            Err(SecretStoreError::DeviceLocked) => {
                fail_locked_watchlist_repeaters(&mut run.progress, cid, cx.fx, |c, fx| {
                    self.record_watchlist_failure(rid, c, F::DeviceLocked, cx.clock, fx)
                })?;
                return self.advance_watchlist_queue(run.progress, cx);
            }
            Err(SecretStoreError::StorageUnavailable(_)) => {
                return self.finish_wl(run.progress, cid, Out::Failed(F::Other), cx);
            }
        };
        if validate_remote_password_length(secret.as_str()).is_err() {
            return self.finish_wl(run.progress, cid, Out::Failed(F::Other), cx);
        }
        let owner = LoginOwner::Watchlist;
        let prio = MeshRequestPriority::Background;
        let mut driver = LoginExchangeDriver::new(owner, rid, run.pk, prio, secret);
        if self.remote_flood_fallback_enabled {
            driver.use_flood_override = after_status_timeout;
            driver.allow_flood_fallback = !after_status_timeout;
        } else {
            driver.use_flood_override = false;
            driver.allow_flood_fallback = false;
        }
        let step = self.start_login_exchange(driver, cx.clock, cx.sq);
        if matches!(&step, LoginDriverStep::InProgress(_)) {
            cx.fx.push(EngineEffect::Push(
                crate::types::PushEvent::WatchlistPhaseChanged {
                    radio_id: rid,
                    contact_id: cid,
                    phase: Ph::LoggingInDirect,
                },
            ));
        }
        self.apply_watchlist_login_step(run, step, cx)
    }

    pub(crate) fn take_watchlist_login(
        &mut self,
        pred: impl FnOnce(&LoginExchangeDriver) -> bool,
    ) -> Option<(Box<WatchlistRun>, Box<LoginExchangeDriver>)> {
        let (run, stage) =
            self.take_wl_if(|_, s| matches!(s, WatchlistStage::LoggingIn(d) if pred(d)))?;
        match stage {
            WatchlistStage::LoggingIn(d) => Some((run, d)),
            _ => None,
        }
    }

    pub(crate) fn apply_watchlist_login_step(
        &mut self,
        mut run: Box<WatchlistRun>,
        step: LoginDriverStep,
        cx: &mut Cx,
    ) -> AppRes {
        let (rid, cid) = (run.progress.radio_id, run.cid);
        match step {
            LoginDriverStep::InProgress(d) => {
                if let Some(a) = self.active.as_mut() {
                    a.watchlist =
                        WatchlistRunState::Running(run, WatchlistStage::LoggingIn(Box::new(d)));
                }
                Ok(())
            }
            LoginDriverStep::Authenticated { info, .. } => {
                let perm = resolve_permission_level(
                    REMOTE_NODE_ROLE_REPEATER,
                    info.is_admin(),
                    info.permissions,
                );
                if let Some(tid) = run.target_id {
                    let ts = Some(f64::from(cx.clock.unix.0));
                    self.store.update_remote_admin_target_login(tid, perm, ts)?;
                    self.mark_remote_admin_target_connected(tid);
                    cx.fx.push(EngineEffect::Push(
                        crate::types::PushEvent::RemoteAdminTargetUpdated {
                            target_id: tid,
                            is_connected: true,
                            permission_level: perm,
                        },
                    ));
                }
                self.clear_watchlist_failure(rid, cid, cx.fx)?;
                (run.did_login, run.login_fw) = (true, info.firmware_level);
                self.start_wl_mesh(run, Ph::FetchingStatus, cx)
            }
            LoginDriverStep::Failed(LoginExchangeFailure::HealContactMissing) => {
                self.clear_watchlist_failure(rid, cid, cx.fx)?;
                self.finish_wl(run.progress, cid, Out::Cancelled, cx)
            }
            LoginDriverStep::Failed(LoginExchangeFailure::Session(e)) => {
                self.finish_wl(run.progress, cid, err_to_outcome(e), cx)
            }
            LoginDriverStep::Failed(LoginExchangeFailure::Remote(_)) => {
                self.finish_wl(run.progress, cid, Out::Failed(F::Other), cx)
            }
        }
    }

    fn record_wl_fw(
        &mut self,
        rid: RadioId,
        cid: UuidBytes,
        ver: Option<&str>,
        now_unix: u32,
    ) -> AppRes {
        if let Some(v) = ver {
            let _ = self.store.update_watchlist_firmware(cid, rid.0, v)?;
        }
        self.watchlist_firmware_checked.insert((rid, cid), now_unix);
        Ok(())
    }

    pub(crate) fn on_watchlist_step_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let Some((run, stage)) = self.take_wl_if(|_, s| !matches!(s, WatchlistStage::LoggingIn(_)))
        else {
            return Ok(());
        };
        let (rid, cid, now_unix) = (run.progress.radio_id, run.cid, cx.clock.unix.0);
        let now = f64::from(now_unix);
        let outcome = match stage {
            WatchlistStage::Status { is_check, .. } => match out {
                Ok(CommandOutput::Status(status)) => {
                    let metrics = status_to_metrics(&status);
                    let _ = self.store.record_node_status_snapshot(
                        &run.pk.0,
                        Some(&metrics),
                        None,
                        None,
                        None,
                        now,
                    )?;
                    self.clear_watchlist_failure(rid, cid, cx.fx)?;
                    let ttl_fresh = self
                        .watchlist_firmware_checked
                        .get(&(rid, cid))
                        .is_some_and(|&checked_at| {
                            now_unix.saturating_sub(checked_at) < WATCHLIST_OWNER_INFO_TTL_SECS
                        });
                    if run.fw_ver.is_some() && ttl_fresh {
                        Out::Succeeded
                    } else if run
                        .login_fw
                        .is_some_and(|l| l < OWNER_INFO_MIN_FIRMWARE_LEVEL)
                    {
                        self.record_wl_fw(rid, cid, run.fw_ver.is_none().then_some(""), now_unix)?;
                        Out::Succeeded
                    } else {
                        return self.start_wl_mesh(run, Ph::FetchingFirmware, cx);
                    }
                }
                Err(SessionError::Timeout) if is_check => {
                    return self.start_repeater_login(run, true, cx);
                }
                Err(SessionError::DeviceError { code })
                    if is_check && code == meshcore::ErrorCode::NotFound.as_byte() =>
                {
                    return self.start_repeater_login(run, false, cx);
                }
                res => err_to_outcome(res.err().unwrap_or(SessionError::InvalidParameter)),
            },
            WatchlistStage::FetchingFirmware(_) => match out {
                Ok(CommandOutput::OwnerInfo(info)) => {
                    self.record_wl_fw(rid, cid, Some(&info.firmware_version), now_unix)?;
                    self.clear_watchlist_failure(rid, cid, cx.fx)?;
                    Out::Succeeded
                }
                Err(SessionError::Preempted | SessionError::Cancelled) => Out::Cancelled,
                Err(SessionError::Timeout) => {
                    let ex = run.fw_ver.as_deref();
                    let legacy =
                        (run.did_login && run.login_fw.is_none() && ex.unwrap_or("").is_empty())
                            || (!run.did_login && ex == Some(""));
                    if legacy {
                        self.record_wl_fw(rid, cid, ex.is_none().then_some(""), now_unix)?;
                        Out::Succeeded
                    } else {
                        Out::Partial(Pm::Firmware)
                    }
                }
                _ => Out::Partial(Pm::Firmware),
            },
            WatchlistStage::FetchingCompanionTelemetry(_) => match out {
                Ok(CommandOutput::Packet(InboundPacket::TelemetryResponse(resp)))
                    if resp.public_key_prefix.as_slice() == &run.pk.0[..6] =>
                {
                    let (entries, loc) =
                        lpp_points_to_snapshot_entries(&decode_lpp(&resp.raw_data));
                    let has_batt = entries.iter().any(|e| {
                        e.channel == WATCHLIST_SELF_TELEMETRY_CHANNEL
                            && e.sensor_type == LppSensorType::Voltage
                    });
                    let has_data = !entries.is_empty() || loc.is_some();
                    if has_data {
                        let e_opt = (!entries.is_empty()).then_some(entries.as_slice());
                        let _ = self
                            .store
                            .record_node_status_snapshot(&run.pk.0, None, e_opt, None, loc, now)?;
                    }
                    if has_batt {
                        Out::Succeeded
                    } else if has_data {
                        Out::Partial(Pm::Battery)
                    } else {
                        Out::Failed(F::Other)
                    }
                }
                res => err_to_outcome(res.err().unwrap_or(SessionError::InvalidParameter)),
            },
            _ => return Ok(()),
        };
        self.finish_wl(run.progress, cid, outcome, cx)
    }

    fn finish_wl(
        &mut self,
        mut p: WatchlistQueue,
        cid: UuidBytes,
        outcome: Out,
        cx: &mut Cx,
    ) -> AppRes {
        let rid = p.radio_id;
        let watched = matches!(outcome, Out::Cancelled)
            || self
                .store
                .fetch_contact_without_avatar_by_id(cid)?
                .is_some_and(|c| c.radio_id == rid.0 && c.is_my_node);
        let outcome = if watched { outcome } else { Out::Cancelled };
        match outcome {
            Out::Failed(kind) => self.record_watchlist_failure(rid, cid, kind, cx.clock, cx.fx)?,
            Out::Succeeded | Out::Partial(_) => self.clear_watchlist_failure(rid, cid, cx.fx)?,
            Out::Cancelled if !watched => self.clear_watchlist_failure(rid, cid, cx.fx)?,
            Out::Cancelled => {}
        }
        p.completed_count += 1;
        p.emit_target(cx.fx, cid, outcome);
        self.advance_watchlist_queue(p, cx)
    }

    pub(crate) fn emit_watchlist_failures(
        radio_id: RadioId,
        entries: Vec<WatchlistFailureEntry>,
        fx: &mut Fx,
    ) {
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::WatchlistFailuresUpdated {
                radio_id,
                failures: entries,
            },
        ));
    }

    pub(crate) fn record_watchlist_failure(
        &mut self,
        rid: RadioId,
        cid: UuidBytes,
        kind: F,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let entries = self
            .store
            .save_watchlist_failure(rid.0, cid, kind, clock.unix.0)?;
        Self::emit_watchlist_failures(rid, entries, fx);
        Ok(())
    }

    pub(crate) fn clear_watchlist_failure(
        &mut self,
        rid: RadioId,
        cid: UuidBytes,
        fx: &mut Fx,
    ) -> AppRes {
        let (removed, entries) = self.store.delete_watchlist_failure(rid.0, cid)?;
        if removed {
            Self::emit_watchlist_failures(rid, entries, fx);
        }
        Ok(())
    }

    pub(crate) fn clear_watchlist_failure_for_public_key(
        &mut self,
        rid: RadioId,
        pk: PublicKey,
        fx: &mut Fx,
    ) -> AppRes {
        let (removed, entries) = self
            .store
            .delete_watchlist_failures_for_public_key(rid.0, &pk.0)?;
        if removed {
            Self::emit_watchlist_failures(rid, entries, fx);
        }
        Ok(())
    }

    pub fn cancel_watchlist_for_contacts(
        &mut self,
        radio_id: RadioId,
        contact_ids: &[UuidBytes],
        clock: EngineClock,
    ) -> AppRes<Fx> {
        let mut fx = Vec::new();
        self.with_sq(clock, &mut fx, |this, cx| {
            this.cancel_watchlist_for_contacts_into(radio_id, contact_ids, cx)
        })?;
        Ok(fx)
    }

    pub(crate) fn cancel_watchlist_for_contacts_into(
        &mut self,
        rid: RadioId,
        ids: &[UuidBytes],
        cx: &mut Cx,
    ) -> AppRes {
        if ids.is_empty() {
            return Ok(());
        }
        for &cid in ids {
            self.clear_watchlist_failure(rid, cid, cx.fx)?;
        }
        let active_hit = match self.active.as_ref().map(|a| &a.watchlist) {
            Some(WatchlistRunState::Running(r, _)) if r.progress.radio_id == rid => {
                ids.contains(&r.cid)
            }
            _ => return Ok(()),
        };
        let prune = |p: &mut WatchlistQueue, fx: &mut Fx| {
            for t in std::mem::take(&mut p.queue) {
                if ids.contains(&t.contact_id) {
                    p.completed_count += 1;
                    p.emit_target(fx, t.contact_id, Out::Cancelled);
                } else {
                    p.queue.push_back(t);
                }
            }
        };
        if active_hit {
            if let Some(mut run) = self.cancel_active_watchlist_state(cx.clock, cx.sq) {
                prune(&mut run.progress, cx.fx);
                return self.finish_wl(run.progress, run.cid, Out::Cancelled, cx);
            }
        } else if let Some(WatchlistRunState::Running(run, _)) =
            self.active.as_mut().map(|a| &mut a.watchlist)
        {
            prune(&mut run.progress, cx.fx);
        }
        Ok(())
    }

    fn take_wl_if(
        &mut self,
        pred: impl FnOnce(&WatchlistRun, &WatchlistStage) -> bool,
    ) -> Option<(Box<WatchlistRun>, WatchlistStage)> {
        let a = self.active.as_mut()?;
        if !matches!(&a.watchlist, WatchlistRunState::Running(r, s) if pred(r, s)) {
            return None;
        }
        match std::mem::take(&mut a.watchlist) {
            WatchlistRunState::Running(r, s) => Some((r, s)),
            WatchlistRunState::Idle => None,
        }
    }

    pub(crate) fn cancel_active_watchlist_state(
        &mut self,
        clock: EngineClock,
        sq: &mut Lq,
    ) -> Option<Box<WatchlistRun>> {
        let state = self
            .active
            .as_mut()
            .map(|a| std::mem::take(&mut a.watchlist))?;
        if let Some(h) = state.active_session_handle() {
            self.cancel_session_handle_into(h, clock, sq);
        }
        match state {
            WatchlistRunState::Running(r, _) => Some(r),
            WatchlistRunState::Idle => None,
        }
    }

    pub(crate) fn abort_watchlist_into(&mut self, cx: &mut Cx) {
        self.teardown_watchlist(Some((cx.clock, cx.sq)), cx.fx);
    }

    pub(crate) fn teardown_watchlist(
        &mut self,
        live_cancel: Option<(EngineClock, &mut Lq)>,
        fx: &mut Fx,
    ) {
        let run = match live_cancel {
            Some((clock, sq)) => self.cancel_active_watchlist_state(clock, sq),
            None => match self
                .active
                .as_mut()
                .map(|a| std::mem::take(&mut a.watchlist))
            {
                Some(WatchlistRunState::Running(run, _)) => Some(run),
                _ => None,
            },
        };
        if let Some(run) = run {
            run.progress.emit_finished(fx, true);
        }
    }

    pub(crate) fn on_watchlist_target_removed(
        &mut self,
        tid: UuidBytes,
        target_pk: Option<PublicKey>,
        cx: &mut Cx,
    ) -> AppRes {
        let hit = self.active.as_ref().is_some_and(|a| {
            matches!(&a.watchlist, WatchlistRunState::Running(r, _) if r.target_id == Some(tid) || target_pk.is_some_and(|pk| r.pk == pk))
        });
        if hit && let Some(run) = self.cancel_active_watchlist_state(cx.clock, cx.sq) {
            self.finish_wl(run.progress, run.cid, Out::Cancelled, cx)?;
        }
        Ok(())
    }
}
