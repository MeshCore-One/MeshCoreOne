use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx};
use crate::link_dispatch::{CommandTag, PendingRouteRestoreStep};
use crate::link_types::SessionError;
use crate::radio_link::CommandOutput;
use crate::sync_channels::ChannelSyncProgress;
use crate::sync_contacts::AdvertSyncRun;
use crate::types::{
    AUTO_ADD_MIN_FIRMWARE_VERSION, CLOCK_DRIFT_SYNC_THRESHOLD_SECS, CLOCK_SYNC_COOLDOWN_MS,
    DirtyScopes, EngineClock, EngineConnectionState, EngineEffect, RESYNC_MAX_RETRY_ATTEMPTS,
    RESYNC_RETRY_INTERVAL_MS, SyncPhaseStatus, SyncResult,
};
use mc1_codecs::{MonotonicMillis, RadioId, UnixSeconds};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::mc1_log;
use mc1_store::store::PendingRouteRestoreRow;
use meshcore::{Command, ErrorCode, InboundPacket};
use std::collections::{BTreeSet, VecDeque};
use tracing::Level;

const AUTO_ADD_MAX_HOPS_LIMIT: u8 = 64;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct AutoResyncState {
    pub(crate) retries_used: u8,
    pub(crate) next_retry_at: Option<MonotonicMillis>,
}

pub(crate) struct PendingRouteRestoreProgress {
    pub(crate) remaining: VecDeque<PendingRouteRestoreRow>,
    pub(crate) current: Option<PendingRouteRestoreRow>,
}

pub(crate) enum SyncRunStage {
    SyncingClockGetTime,
    SyncingClockSetTime,
    GettingAutoAddConfig,
    ExportingPrivateKey,
    RestoringPendingRoutes(Box<PendingRouteRestoreProgress>),
    SyncingContacts,
    SyncingChannels(Box<ChannelSyncProgress>),
    PollingMessages { anchor: UnixSeconds },
}

pub(crate) struct ActiveSyncRun {
    pub(crate) is_auto_resync_retry: bool,
    pub(crate) stage: SyncRunStage,
    pub(crate) contacts_status: SyncPhaseStatus,
    pub(crate) channels_status: SyncPhaseStatus,
    pub(crate) messages_status: SyncPhaseStatus,
    pub(crate) failed_channel_indices: Vec<u8>,
}

impl ActiveSyncRun {
    fn new(is_auto_resync_retry: bool, stage: SyncRunStage) -> Self {
        Self {
            is_auto_resync_retry,
            stage,
            contacts_status: SyncPhaseStatus::Skipped,
            channels_status: SyncPhaseStatus::Skipped,
            messages_status: SyncPhaseStatus::Skipped,
            failed_channel_indices: Vec::new(),
        }
    }
}

#[derive(Default)]
pub(crate) enum ActiveSyncWork {
    #[default]
    Idle,
    Ordinary(ActiveSyncRun),
    Advert(AdvertSyncRun),
    ChannelRetry(Box<ChannelSyncProgress>),
}

#[derive(Default)]
pub(crate) struct SyncState {
    pub(crate) work: ActiveSyncWork,
    pub(crate) waiting_ordinary_sync: bool,
    pub(crate) suppress_notifications: bool,
    pub(crate) blocked_names: BTreeSet<String>,
    pub(crate) sync_activity_active: bool,
    pub(crate) last_clock_sync_at: Option<MonotonicMillis>,
    pub(crate) auto_add_config_synced: bool,
    pub(crate) resync_budget: Option<AutoResyncState>,
    pub(crate) channel_sync_retry: Option<AutoResyncState>,
    pub(crate) active_conversation_contact: Option<UuidBytes>,
    pub(crate) active_conversation_channel: Option<UuidBytes>,
}

impl SyncState {
    pub(crate) fn is_idle(&self) -> bool {
        matches!(self.work, ActiveSyncWork::Idle)
    }

    pub(crate) fn active_run(&self) -> Option<&ActiveSyncRun> {
        match &self.work {
            ActiveSyncWork::Ordinary(r) => Some(r),
            _ => None,
        }
    }

    pub(crate) fn active_run_mut(&mut self) -> Option<&mut ActiveSyncRun> {
        match &mut self.work {
            ActiveSyncWork::Ordinary(r) => Some(r),
            _ => None,
        }
    }

    pub(crate) fn channel_progress_mut(&mut self) -> Option<&mut ChannelSyncProgress> {
        match &mut self.work {
            ActiveSyncWork::Ordinary(run) => match &mut run.stage {
                SyncRunStage::SyncingChannels(p) => Some(p),
                _ => None,
            },
            ActiveSyncWork::ChannelRetry(p) => Some(p),
            _ => None,
        }
    }

    pub(crate) fn next_deadline(&self, can_auto_resync: bool) -> Option<MonotonicMillis> {
        if !can_auto_resync || !self.is_idle() {
            return None;
        }
        [
            self.resync_budget.and_then(|s| s.next_retry_at),
            self.channel_sync_retry.and_then(|s| s.next_retry_at),
        ]
        .into_iter()
        .flatten()
        .min()
    }

    pub(crate) fn is_polling_messages(&self) -> bool {
        matches!(
            self.active_run().map(|r| &r.stage),
            Some(SyncRunStage::PollingMessages { .. })
        )
    }

    pub(crate) fn is_contact_sync_in_flight(&self) -> bool {
        matches!(
            &self.work,
            ActiveSyncWork::Ordinary(ActiveSyncRun {
                stage: SyncRunStage::SyncingContacts,
                ..
            }) | ActiveSyncWork::Advert(_)
        )
    }

    pub(crate) fn is_clock_sync_due(&self, now: MonotonicMillis) -> bool {
        self.last_clock_sync_at
            .is_none_or(|last| now.0.saturating_sub(last.0) >= CLOCK_SYNC_COOLDOWN_MS)
    }
}

impl AppEngine {
    pub(crate) fn start_connection_established_sync(&mut self, cx: &mut Cx) -> AppRes {
        let Some(state) = self.session_mut().map(|s| {
            s.enter_syncing();
            EngineConnectionState::Syncing {
                generation: s.generation,
                radio_id: s.radio_id,
                public_key: s.public_key,
                endpoint: s.endpoint.clone(),
                capabilities: s.capabilities(),
            }
        }) else {
            return Ok(());
        };
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::ConnectionStateChanged(state),
        ));
        self.begin_ordinary_sync(cx)
    }

    pub(crate) fn handle_trigger_full_sync(
        &mut self,
        force_full_sync: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if force_full_sync && let Some(s) = self.session_mut() {
            s.sync.auto_add_config_synced = false;
        }
        self.with_sq(clock, fx, |this, cx| this.begin_ordinary_sync(cx))
    }

    pub(crate) fn begin_ordinary_sync(&mut self, cx: &mut Cx) -> AppRes {
        self.begin_ordinary_sync_internal(false, cx)
    }

    pub(crate) fn begin_ordinary_sync_internal(
        &mut self,
        is_auto_resync_retry: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(radio_id) = self
            .session()
            .filter(|s| s.is_syncing_or_ready())
            .map(|s| s.radio_id)
        else {
            return Err(AppEngineError::NotConnected);
        };
        match self.session().map(|s| &s.sync.work) {
            Some(ActiveSyncWork::Ordinary(_)) => return Ok(()),
            Some(ActiveSyncWork::Advert(_) | ActiveSyncWork::ChannelRetry(_)) => {
                if let Some(s) = self.session_mut() {
                    s.sync.waiting_ordinary_sync = true;
                }
                return Ok(());
            }
            _ => {}
        }
        self.load_and_sweep_blocked_names(radio_id)?;
        if let Some(s) = self.session_for_mut(radio_id) {
            let sync = &mut s.sync;
            sync.waiting_ordinary_sync = false;
            if !is_auto_resync_retry {
                sync.resync_budget = None;
            }
            sync.channel_sync_retry = None;
            sync.suppress_notifications = true;
            sync.sync_activity_active = true;
            sync.work = ActiveSyncWork::Ordinary(ActiveSyncRun::new(
                is_auto_resync_retry,
                SyncRunStage::SyncingClockGetTime,
            ));
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::SyncActivityStarted,
        ));
        self.start_clock_sync_stage(cx)
    }

    fn start_clock_sync_stage(&mut self, cx: &mut Cx) -> AppRes {
        let due = self
            .session()
            .is_some_and(|s| s.sync.is_clock_sync_due(cx.clock.monotonic));
        if !due {
            return self.start_auto_add_config_stage(cx);
        }
        if let Some(s) = self.session_mut()
            && let Some(run) = s.sync.active_run_mut()
        {
            run.stage = SyncRunStage::SyncingClockGetTime;
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::SyncClockGetTime,
            Command::GetTime,
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue radio clock read", pub error = %err);
            return self.start_auto_add_config_stage(cx);
        }
        Ok(())
    }

    pub(crate) fn on_sync_clock_get_time_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let in_sync_stage = self.session().is_some_and(|s| {
            matches!(
                s.sync.active_run().map(|r| &r.stage),
                Some(SyncRunStage::SyncingClockGetTime)
            )
        });
        match out {
            Ok(CommandOutput::Packet(InboundPacket::CurrentTime(radio_unix))) => {
                if let Some(s) = self.session_mut() {
                    s.sync.last_clock_sync_at = Some(cx.clock.monotonic);
                }
                if cx.clock.unix.0 > radio_unix.saturating_add(CLOCK_DRIFT_SYNC_THRESHOLD_SECS) {
                    if in_sync_stage {
                        if let Some(s) = self.session_mut()
                            && let Some(run) = s.sync.active_run_mut()
                        {
                            run.stage = SyncRunStage::SyncingClockSetTime;
                        }
                        if let Err(err) = self.enqueue_command_into(
                            CommandTag::SyncClockSetTime,
                            Command::SetTime {
                                timestamp_secs: cx.clock.unix.0,
                            },
                            cx.clock,
                            cx.sq,
                        ) {
                            mc1_log!(Level::WARN, "failed to enqueue radio clock set", pub error = %err);
                            return self.start_auto_add_config_stage(cx);
                        }
                        return Ok(());
                    }
                    if let Err(err) = self.enqueue_command_into(
                        CommandTag::FireAndForget(Some("radio clock update")),
                        Command::SetTime {
                            timestamp_secs: cx.clock.unix.0,
                        },
                        cx.clock,
                        cx.sq,
                    ) {
                        mc1_log!(Level::WARN, "failed to enqueue radio clock set", pub error = %err);
                    }
                }
            }
            Ok(_) => mc1_log!(Level::WARN, "unexpected output for radio clock read"),
            Err(err) => mc1_log!(Level::WARN, "radio clock read failed", pub error = %err),
        }
        if in_sync_stage {
            return self.start_auto_add_config_stage(cx);
        }
        Ok(())
    }

    pub(crate) fn on_sync_clock_set_time_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        if let Err(err) = out {
            mc1_log!(Level::WARN, "radio clock set failed", pub error = %err);
        }
        if self.session().is_some_and(|s| {
            matches!(
                s.sync.active_run().map(|r| &r.stage),
                Some(SyncRunStage::SyncingClockSetTime)
            )
        }) {
            return self.start_auto_add_config_stage(cx);
        }
        Ok(())
    }

    fn start_auto_add_config_stage(&mut self, cx: &mut Cx) -> AppRes {
        let should_query = self.session().is_some_and(|s| {
            s.firmware_version >= AUTO_ADD_MIN_FIRMWARE_VERSION && !s.sync.auto_add_config_synced
        });
        if !should_query {
            return self.start_export_private_key_stage(cx);
        }
        if let Some(s) = self.session_mut()
            && let Some(run) = s.sync.active_run_mut()
        {
            run.stage = SyncRunStage::GettingAutoAddConfig;
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::SyncGetAutoAddConfig,
            Command::GetAutoAddConfig,
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue GetAutoAddConfig", pub error = %err);
            return self.start_export_private_key_stage(cx);
        }
        Ok(())
    }

    pub(crate) fn on_sync_get_auto_add_config_finished(
        &mut self,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(radio_id) = self
            .session()
            .filter(|s| {
                matches!(
                    s.sync.active_run().map(|r| &r.stage),
                    Some(SyncRunStage::GettingAutoAddConfig)
                )
            })
            .map(|s| s.radio_id)
        else {
            return Ok(());
        };
        match out {
            Ok(CommandOutput::Packet(InboundPacket::AutoAddConfig(cfg))) => {
                let max_hops = cfg.max_hops.min(AUTO_ADD_MAX_HOPS_LIMIT);
                if let Err(err) =
                    self.store
                        .update_device_auto_add_config(radio_id.0, cfg.bitmask, max_hops)
                {
                    mc1_log!(Level::WARN, "failed to persist auto-add config", pub error = %err);
                } else {
                    if let Some(s) = self.session_for_mut(radio_id) {
                        s.sync.auto_add_config_synced = true;
                    }
                    cx.fx.push(EngineEffect::Dirty(
                        DirtyScopes::DEVICES | DirtyScopes::SETTINGS,
                    ));
                }
            }
            Err(SessionError::FeatureDisabled) => {
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.sync.auto_add_config_synced = true;
                }
            }
            Err(SessionError::DeviceError { code })
                if code == ErrorCode::UnsupportedCommand.as_byte() =>
            {
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.sync.auto_add_config_synced = true;
                }
            }
            Ok(_) => mc1_log!(Level::WARN, "unexpected output for GetAutoAddConfig"),
            Err(err) => mc1_log!(Level::WARN, "GetAutoAddConfig failed", pub error = %err),
        }
        self.start_export_private_key_stage(cx)
    }

    fn start_export_private_key_stage(&mut self, cx: &mut Cx) -> AppRes {
        let needs_key = self
            .session()
            .is_some_and(|s| s.radio_private_key.is_none() && !s.private_key_export_unsupported);
        if !needs_key {
            return self.start_pending_route_restores_stage(cx);
        }
        if let Some(s) = self.session_mut()
            && let Some(run) = s.sync.active_run_mut()
        {
            run.stage = SyncRunStage::ExportingPrivateKey;
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::SyncExportPrivateKey,
            Command::ExportPrivateKey,
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue ExportPrivateKey", pub error = %err);
            return self.start_pending_route_restores_stage(cx);
        }
        Ok(())
    }

    pub(crate) fn on_sync_export_private_key_finished(
        &mut self,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let first_err = self.on_export_private_key_finished(out, cx.fx).err();
        let next_res = self.start_pending_route_restores_stage(cx);
        if let Some(err) = first_err {
            Err(err)
        } else {
            next_res
        }
    }

    fn start_pending_route_restores_stage(&mut self, cx: &mut Cx) -> AppRes {
        let Some((radio_id, erase_in_progress)) = self
            .session()
            .filter(|s| s.sync.active_run().is_some())
            .map(|s| (s.radio_id, s.erase_in_progress))
        else {
            return Ok(());
        };
        if erase_in_progress {
            return self.start_contact_sync_stage(cx);
        }
        let rows = match self.store.fetch_pending_route_restores(radio_id.0) {
            Ok(rows) => rows,
            Err(err) => {
                let _ = self.start_contact_sync_stage(cx);
                return Err(AppEngineError::Storage(err));
            }
        };
        if rows.is_empty() {
            return self.start_contact_sync_stage(cx);
        }
        if let Some(s) = self.session_for_mut(radio_id)
            && let Some(run) = s.sync.active_run_mut()
        {
            run.stage =
                SyncRunStage::RestoringPendingRoutes(Box::new(PendingRouteRestoreProgress {
                    remaining: VecDeque::from(rows),
                    current: None,
                }));
        }
        self.advance_pending_route_restore(cx)
    }

    fn advance_pending_route_restore(&mut self, cx: &mut Cx) -> AppRes {
        let next_pk = self.session_mut().and_then(|s| {
            let SyncRunStage::RestoringPendingRoutes(progress) =
                &mut s.sync.active_run_mut()?.stage
            else {
                return None;
            };
            let next = progress.remaining.pop_front();
            let pk = next.as_ref().map(|r| r.public_key);
            progress.current = next;
            pk
        });
        let Some(public_key) = next_pk else {
            return self.start_contact_sync_stage(cx);
        };
        if let Err(err) = self.enqueue_command_into(
            CommandTag::SyncPendingRouteRestore {
                step: PendingRouteRestoreStep::GetContact,
            },
            Command::GetContactByKey { public_key },
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(
                Level::WARN,
                "failed to enqueue pending route restore lookup",
                pub error = %err
            );
            return self.start_contact_sync_stage(cx);
        }
        Ok(())
    }

    fn delete_pending_route_restore_and_advance(
        &mut self,
        radio_id: RadioId,
        public_key: &[u8; 32],
        cx: &mut Cx,
    ) -> AppRes {
        let first_err = self
            .store
            .delete_pending_route_restore(radio_id.0, public_key)
            .err()
            .map(AppEngineError::Storage);
        let next_res = self.advance_pending_route_restore(cx);
        if let Some(err) = first_err {
            Err(err)
        } else {
            next_res
        }
    }

    pub(crate) fn on_sync_pending_route_restore_finished(
        &mut self,
        step: PendingRouteRestoreStep,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some((radio_id, row)) = self.session().and_then(|s| {
            let SyncRunStage::RestoringPendingRoutes(progress) = &s.sync.active_run()?.stage else {
                return None;
            };
            Some((s.radio_id, progress.current.clone()?))
        }) else {
            return Ok(());
        };
        match (step, out) {
            (PendingRouteRestoreStep::GetContact, Ok(CommandOutput::Contact(Some(mut live)))) => {
                live.out_path =
                    meshcore::MeshPath::from_wire_lossy(row.out_path_length, &row.out_path);
                if let Err(err) = self.enqueue_command_into(
                    CommandTag::SyncPendingRouteRestore {
                        step: PendingRouteRestoreStep::ApplyRestore,
                    },
                    Command::UpdateContact(live),
                    cx.clock,
                    cx.sq,
                ) {
                    mc1_log!(
                        Level::WARN,
                        "failed to enqueue pending route restore write",
                        pub error = %err
                    );
                    return self.start_contact_sync_stage(cx);
                }
                Ok(())
            }
            (PendingRouteRestoreStep::GetContact, Ok(CommandOutput::Contact(None)))
            | (PendingRouteRestoreStep::ApplyRestore, Ok(_)) => {
                self.delete_pending_route_restore_and_advance(radio_id, &row.public_key, cx)
            }
            (_, Err(SessionError::DeviceError { code }))
                if code == ErrorCode::NotFound.as_byte() =>
            {
                self.delete_pending_route_restore_and_advance(radio_id, &row.public_key, cx)
            }
            (PendingRouteRestoreStep::GetContact, Ok(_) | Err(_)) => {
                mc1_log!(Level::WARN, "pending route restore lookup failed");
                self.advance_pending_route_restore(cx)
            }
            (PendingRouteRestoreStep::ApplyRestore, Err(err)) => {
                mc1_log!(
                    Level::WARN,
                    "pending route restore write failed",
                    pub error = %err
                );
                self.advance_pending_route_restore(cx)
            }
        }
    }

    pub(crate) fn load_and_sweep_blocked_names(&mut self, radio_id: RadioId) -> AppRes {
        let mut blocked = BTreeSet::new();
        for c in self.store.fetch_blocked_contacts(radio_id.0)? {
            if !c.name.is_empty() {
                blocked.insert(c.name);
            }
        }
        for s in self.store.fetch_blocked_channel_senders(radio_id.0)? {
            if !s.name.is_empty() {
                blocked.insert(s.name);
            }
        }
        let already = self
            .swept_blocked_names
            .get(&radio_id)
            .cloned()
            .unwrap_or_default();
        for name in blocked.difference(&already) {
            let _ = self
                .store
                .delete_channel_messages_from_sender(radio_id.0, name)?;
        }
        self.swept_blocked_names.insert(radio_id, blocked.clone());
        let match_keys = blocked
            .iter()
            .filter_map(|name| mc1_codecs::ChannelSenderDisplayName::normalize(name))
            .map(|n| n.match_key)
            .collect();
        if let Some(s) = self.session_for_mut(radio_id) {
            s.sync.blocked_names = match_keys;
        }
        Ok(())
    }

    pub(crate) fn handle_refresh_blocked_names(&mut self) -> AppRes {
        match self.session().map(|s| s.radio_id) {
            Some(rid) => self.load_and_sweep_blocked_names(rid),
            None => Ok(()),
        }
    }

    pub(crate) fn end_sync_activity_once(&mut self, fx: &mut Fx) {
        if let Some(s) = self.session_mut()
            && std::mem::replace(&mut s.sync.sync_activity_active, false)
        {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::SyncActivityEnded,
            ));
        }
    }

    pub(crate) fn complete_active_sync(&mut self, cx: &mut Cx) -> AppRes {
        self.end_sync_activity_once(cx.fx);
        let Some((run, generation, radio_id, was_syncing)) = self.session_mut().and_then(|s| {
            let run = match std::mem::take(&mut s.sync.work) {
                ActiveSyncWork::Ordinary(r) => r,
                other => {
                    s.sync.work = other;
                    return None;
                }
            };
            s.sync.suppress_notifications = false;
            Some((run, s.generation, s.radio_id, s.is_syncing()))
        }) else {
            return Ok(());
        };
        let result = SyncResult {
            contacts: run.contacts_status,
            channels: run.channels_status,
            messages: run.messages_status,
            failed_channel_indices: run.failed_channel_indices,
        };
        let usable = result.is_connection_usable();
        let channels_failed = result.channels == SyncPhaseStatus::Failed;
        let is_auto_resync_retry = run.is_auto_resync_retry;
        cx.fx
            .push(EngineEffect::Push(crate::types::PushEvent::SyncCompleted {
                radio_id,
                result,
            }));
        if usable {
            if let Some(s) = self.session_for_mut(radio_id) {
                s.sync.resync_budget = None;
                s.sync.channel_sync_retry = if channels_failed {
                    Some(AutoResyncState {
                        retries_used: 0,
                        next_retry_at: Some(MonotonicMillis(
                            cx.clock
                                .monotonic
                                .0
                                .saturating_add(RESYNC_RETRY_INTERVAL_MS),
                        )),
                    })
                } else {
                    None
                };
            }
            if was_syncing {
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.enter_ready();
                    let state = EngineConnectionState::Ready {
                        generation: s.generation,
                        radio_id: s.radio_id,
                        public_key: s.public_key,
                        endpoint: s.endpoint.clone(),
                        capabilities: s.capabilities(),
                    };
                    cx.fx.push(EngineEffect::Push(
                        crate::types::PushEvent::ConnectionStateChanged(state),
                    ));
                }
                self.on_connection_ready_wake_send_queue(cx)?;
                self.emit_wifi_state_for_ready(radio_id, cx.fx);
            } else {
                self.try_start_next_channel_send(cx)?;
            }
            self.maybe_start_auto_timezone_sync(cx)?;
        } else {
            let exhausted = self.session_for_mut(radio_id).is_some_and(|s| {
                if !s.is_syncing_or_ready() {
                    s.sync.resync_budget = None;
                    return false;
                }
                let retries_used = if is_auto_resync_retry {
                    s.sync
                        .resync_budget
                        .map_or(RESYNC_MAX_RETRY_ATTEMPTS, |b| b.retries_used)
                } else {
                    0
                };
                if is_auto_resync_retry && retries_used >= RESYNC_MAX_RETRY_ATTEMPTS {
                    s.sync.resync_budget = None;
                    return true;
                }
                s.sync.resync_budget = Some(AutoResyncState {
                    retries_used,
                    next_retry_at: Some(MonotonicMillis(
                        cx.clock
                            .monotonic
                            .0
                            .saturating_add(RESYNC_RETRY_INTERVAL_MS),
                    )),
                });
                false
            });
            if exhausted {
                cx.fx
                    .push(EngineEffect::Push(crate::types::PushEvent::SyncExhausted {
                        radio_id,
                        generation,
                    }));
                if was_syncing {
                    self.teardown_active_connection(true, false, None, cx.fx)?;
                    return Ok(());
                }
            }
        }
        self.maybe_rearm_or_fire_live_delta_sync(cx)
    }

    pub(crate) fn fire_due_sync_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        let fire_resync = self.session_mut().is_some_and(|s| {
            if !s.is_syncing_or_ready() || !s.sync.is_idle() {
                return false;
            }
            let Some(budget) = s.sync.resync_budget.as_mut() else {
                return false;
            };
            if budget.next_retry_at.is_none_or(|due| clock.monotonic < due) {
                return false;
            }
            budget.next_retry_at = None;
            budget.retries_used = budget.retries_used.saturating_add(1);
            true
        });
        if fire_resync {
            return self.with_sq(clock, fx, |this, cx| {
                this.begin_ordinary_sync_internal(true, cx)
            });
        }
        let fire_channel_retry = self.session_mut().is_some_and(|s| {
            if !s.is_ready() || !s.sync.is_idle() {
                return false;
            }
            let Some(budget) = s.sync.channel_sync_retry.as_mut() else {
                return false;
            };
            if budget.next_retry_at.is_none_or(|due| clock.monotonic < due) {
                return false;
            }
            budget.next_retry_at = None;
            budget.retries_used = budget.retries_used.saturating_add(1);
            true
        });
        if fire_channel_retry {
            return self.with_sq(clock, fx, |this, cx| this.start_channel_sync_retry(cx));
        }
        Ok(())
    }

    pub(crate) fn maybe_promote_waiting_ordinary_sync(&mut self, cx: &mut Cx) -> AppRes {
        if self
            .session_mut()
            .is_some_and(|s| std::mem::take(&mut s.sync.waiting_ordinary_sync))
        {
            return self.begin_ordinary_sync(cx);
        }
        self.maybe_rearm_or_fire_live_delta_sync(cx)
    }

    pub(crate) fn handle_foreground_sync_resume(
        &mut self,
        utc_offset_secs: Option<i32>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if let Some(offset) = utc_offset_secs {
            self.set_active_utc_offset_secs(offset);
        }
        self.with_sq(clock, fx, |this, cx| {
            if this.session().is_some_and(|s| {
                s.is_ready() && s.sync.is_idle() && s.sync.is_clock_sync_due(cx.clock.monotonic)
            }) && let Err(err) = this.enqueue_command_into(
                CommandTag::SyncClockGetTime,
                Command::GetTime,
                cx.clock,
                cx.sq,
            ) {
                mc1_log!(Level::WARN, "failed to enqueue foreground radio clock read", pub error = %err);
            }
            this.on_app_foregrounded_live_discovery(cx)?;
            this.maybe_start_auto_timezone_sync(cx)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::remote_login::tests::{ack_writes, clk, pk, ready_engine, send_frames};
    use crate::types::{EngineInput, LinkDropReason};
    use meshcore::{CommandCode, ContactType, FLOOD_PATH_LEN_SENTINEL, ResponseCode};

    fn contact_frame(public_key: [u8; 32], name: &str, out_path_len: u8, path: &[u8]) -> Vec<u8> {
        let mut f = vec![ResponseCode::Contact.as_byte()];
        f.extend_from_slice(&public_key);
        f.push(ContactType::Repeater.as_byte());
        f.push(0);
        f.push(out_path_len);
        let mut path_buf = [0u8; 64];
        path_buf[..path.len()].copy_from_slice(path);
        f.extend_from_slice(&path_buf);
        let mut name_buf = [0u8; 32];
        name_buf[..name.len()].copy_from_slice(name.as_bytes());
        f.extend_from_slice(&name_buf);
        f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
        f.extend_from_slice(&0i32.to_le_bytes());
        f.extend_from_slice(&0i32.to_le_bytes());
        f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
        f
    }

    #[test]
    fn reconnect_replays_pending_route_restores_before_get_contacts() {
        let (_dir, store, mut e, g1, rid) = ready_engine();
        let pk_a = pk(0x51);
        let pk_b = pk(0x52);
        store
            .save_pending_route_restore(&PendingRouteRestoreRow {
                radio_id: rid.0,
                public_key: pk_a,
                out_path_length: 2,
                out_path: vec![0xAA, 0xBB],
                created_at_ms: 1_700_000_001_000,
            })
            .unwrap();
        store
            .save_pending_route_restore(&PendingRouteRestoreRow {
                radio_id: rid.0,
                public_key: pk_b,
                out_path_length: 1,
                out_path: vec![0xCC],
                created_at_ms: 1_700_000_002_000,
            })
            .unwrap();

        e.step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: LinkDropReason::ConnectionLost,
            },
            clk(2_000),
        )
        .unwrap();

        let fx0 = e
            .step(
                EngineInput::TransportConnected {
                    endpoint: None,
                    utc_offset_secs: None,
                },
                clk(3_000),
            )
            .unwrap();
        let g2 = send_frames(&fx0)[0].0;
        let rx = |e: &mut AppEngine, data: Vec<u8>, ms: u64| {
            e.step(
                EngineInput::InboundFrame {
                    generation: g2,
                    bytes: data,
                },
                clk(ms),
            )
            .unwrap()
        };

        let mut dev = vec![ResponseCode::DeviceInfo.as_byte(), 8, 50, 0, 0, 0, 0, 0];
        dev.extend_from_slice(b"2026        ");
        dev.extend_from_slice(b"Test                                    ");
        dev.extend_from_slice(b"v1.8.0              ");
        let fx_dev = rx(&mut e, dev, 3_010);
        ack_writes(&mut e, &fx_dev, 3_015);

        let mut self_info = vec![ResponseCode::SelfInfo.as_byte(), 1, 20, 22];
        self_info.extend_from_slice(&pk(0x11));
        self_info.extend_from_slice(&[0u8; 8]);
        self_info.extend_from_slice(&[0u8; 4]);
        self_info.extend_from_slice(&910_525u32.to_le_bytes());
        self_info.extend_from_slice(&62_500u32.to_le_bytes());
        self_info.extend_from_slice(&[11, 5]);
        self_info.extend_from_slice(b"Radio");
        let mut pending: VecDeque<_> = send_frames(&rx(&mut e, self_info, 3_020)).into();

        let mut saw_ops = Vec::new();
        let mut restored_update_frame = None;
        let mut ms = 3_030;
        while e
            .active()
            .is_some_and(|a| a.phase() != crate::ConnectionPhase::Ready)
        {
            let (_, _, bytes) = pending.pop_front().expect("stalled during reconnect sync");
            let op = CommandCode::from_byte(bytes[0]).unwrap();
            saw_ops.push(op);
            let replies = match op {
                CommandCode::GetTime => {
                    let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                    f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                    vec![f]
                }
                CommandCode::ExportPrivateKey => vec![vec![ResponseCode::Disabled.as_byte()]],
                CommandCode::GetContactByKey => {
                    let req_pk = &bytes[1..33];
                    if req_pk == pk_a {
                        vec![contact_frame(pk_a, "RepA", FLOOD_PATH_LEN_SENTINEL, &[])]
                    } else {
                        assert_eq!(req_pk, pk_b);
                        vec![vec![
                            ResponseCode::Error.as_byte(),
                            ErrorCode::NotFound.as_byte(),
                        ]]
                    }
                }
                CommandCode::UpdateContact => {
                    restored_update_frame = Some(bytes.clone());
                    vec![vec![ResponseCode::Ok.as_byte()]]
                }
                CommandCode::GetContacts => vec![
                    vec![ResponseCode::ContactStart.as_byte(), 1, 0, 0, 0],
                    contact_frame(pk_a, "RepA", 2, &[0xAA, 0xBB]),
                    {
                        let mut f = vec![ResponseCode::ContactEnd.as_byte()];
                        f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                        f
                    },
                ],
                CommandCode::GetMessage => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                _ => vec![vec![ResponseCode::Ok.as_byte()]],
            };
            for r in replies {
                ms += 10;
                pending.extend(send_frames(&rx(&mut e, r, ms)));
            }
        }

        let update = restored_update_frame.expect("UpdateContact must replay saved route");
        assert_eq!(&update[1..33], &pk_a);
        assert_eq!(update[35], 2);
        assert_eq!(&update[36..38], &[0xAA, 0xBB]);

        let update_pos = saw_ops
            .iter()
            .position(|&op| op == CommandCode::UpdateContact)
            .unwrap();
        let contacts_pos = saw_ops
            .iter()
            .position(|&op| op == CommandCode::GetContacts)
            .unwrap();
        assert!(update_pos < contacts_pos);
        assert!(
            store
                .fetch_pending_route_restores(rid.0)
                .unwrap()
                .is_empty()
        );

        let synced_a = store
            .fetch_contact_without_avatar_by_public_key(rid.0, &pk_a)
            .unwrap()
            .unwrap();
        assert_eq!(synced_a.out_path_length, 2);
        assert_eq!(synced_a.out_path, vec![0xAA, 0xBB]);
    }
}
