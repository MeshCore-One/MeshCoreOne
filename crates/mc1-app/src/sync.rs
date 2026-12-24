use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx};
use crate::link_dispatch::CommandTag;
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
use meshcore::{Command, ErrorCode, InboundPacket};
use std::collections::BTreeSet;
use tracing::Level;

const AUTO_ADD_MAX_HOPS_LIMIT: u8 = 64;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct PendingOrdinarySync {
    pub(crate) force_full_sync: bool,
    pub(crate) is_initial_connection: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct AutoResyncState {
    pub(crate) force_full_sync: bool,
    pub(crate) retries_used: u8,
    pub(crate) next_retry_at: Option<MonotonicMillis>,
}

pub(crate) enum SyncRunStage {
    SyncingClockGetTime,
    SyncingClockSetTime,
    GettingAutoAddConfig,
    ExportingPrivateKey,
    SyncingContacts(Option<u32>),
    SyncingChannels(Box<ChannelSyncProgress>),
    PollingMessages { anchor: UnixSeconds },
    StartingAutoFetch,
}

pub(crate) struct ActiveSyncRun {
    pub(crate) force_full_sync: bool,
    pub(crate) is_auto_resync_retry: bool,
    pub(crate) stage: SyncRunStage,
    pub(crate) contacts_status: SyncPhaseStatus,
    pub(crate) channels_status: SyncPhaseStatus,
    pub(crate) messages_status: SyncPhaseStatus,
    pub(crate) failed_channel_indices: Vec<u8>,
}

impl ActiveSyncRun {
    fn new(force_full_sync: bool, is_auto_resync_retry: bool, stage: SyncRunStage) -> Self {
        Self {
            force_full_sync,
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
}

#[derive(Default)]
pub(crate) struct SyncState {
    pub(crate) work: ActiveSyncWork,
    pub(crate) waiting_ordinary_sync: Option<PendingOrdinarySync>,
    pub(crate) suppress_notifications: bool,
    pub(crate) blocked_names: BTreeSet<String>,
    pub(crate) sync_activity_active: bool,
    pub(crate) full_contact_sync_completed: bool,
    pub(crate) last_clock_sync_at: Option<MonotonicMillis>,
    pub(crate) auto_add_config_synced: bool,
    pub(crate) contacts_iter_may_be_dirty: bool,
    pub(crate) message_drain_retry: Option<(Option<MonotonicMillis>, u8)>,
    pub(crate) resync_budget: Option<AutoResyncState>,
    pub(crate) active_conversation_contact: Option<UuidBytes>,
    pub(crate) active_conversation_channel: Option<u8>,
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

    pub(crate) fn next_deadline(&self, can_auto_resync: bool) -> Option<MonotonicMillis> {
        if !can_auto_resync || !self.is_idle() {
            return None;
        }
        [
            self.resync_budget.and_then(|s| s.next_retry_at),
            self.message_drain_retry.and_then(|(dl, _)| dl),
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
                stage: SyncRunStage::SyncingContacts(_),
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
        let Some((generation, radio_id, force_full_sync)) = self
            .active
            .as_ref()
            .and_then(|a| Some((a.generation, a.radio_id?, a.initial_force_full_sync)))
        else {
            return Ok(());
        };
        if let Some(a) = self.active.as_mut() {
            a.lifecycle = ConnectionLifecycle::Syncing;
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::ConnectionStateChanged(EngineConnectionState::Syncing {
                generation,
                radio_id,
            }),
        ));
        self.begin_ordinary_sync(force_full_sync, true, cx)
    }

    pub(crate) fn handle_trigger_full_sync(
        &mut self,
        force_full_sync: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        self.with_sq(clock, fx, |this, cx| {
            this.begin_ordinary_sync(force_full_sync, false, cx)
        })
    }

    pub(crate) fn begin_ordinary_sync(
        &mut self,
        force_full_sync: bool,
        is_initial_connection: bool,
        cx: &mut Cx,
    ) -> AppRes {
        self.begin_ordinary_sync_internal(force_full_sync, is_initial_connection, false, cx)
    }

    pub(crate) fn begin_ordinary_sync_internal(
        &mut self,
        force_full_sync: bool,
        is_initial_connection: bool,
        is_auto_resync_retry: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(radio_id) = self.active.as_ref().and_then(|a| {
            matches!(
                a.lifecycle,
                ConnectionLifecycle::Syncing | ConnectionLifecycle::Ready
            )
            .then_some(a.radio_id)
            .flatten()
        }) else {
            return Err(AppEngineError::NotConnected);
        };
        match self.active.as_ref().map(|a| &a.sync.work) {
            Some(ActiveSyncWork::Ordinary(_)) => return Ok(()),
            Some(ActiveSyncWork::Advert(_)) => {
                if let Some(a) = self.active.as_mut() {
                    let prev = a.sync.waiting_ordinary_sync;
                    a.sync.waiting_ordinary_sync = Some(PendingOrdinarySync {
                        force_full_sync: force_full_sync || prev.is_some_and(|w| w.force_full_sync),
                        is_initial_connection: is_initial_connection
                            || prev.is_some_and(|w| w.is_initial_connection),
                    });
                }
                return Ok(());
            }
            _ => {}
        }
        self.load_and_sweep_blocked_names(radio_id)?;
        if let Some(a) = self.active.as_mut() {
            let s = &mut a.sync;
            s.waiting_ordinary_sync = None;
            if !is_auto_resync_retry {
                s.resync_budget = None;
            }
            s.suppress_notifications = true;
            s.sync_activity_active = true;
            s.work = ActiveSyncWork::Ordinary(ActiveSyncRun::new(
                force_full_sync,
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
            .active
            .as_ref()
            .is_some_and(|a| a.sync.is_clock_sync_due(cx.clock.monotonic));
        if !due {
            return self.start_auto_add_config_stage(cx);
        }
        if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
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
        let in_sync_stage = self.active.as_ref().is_some_and(|a| {
            matches!(
                a.sync.active_run().map(|r| &r.stage),
                Some(SyncRunStage::SyncingClockGetTime)
            )
        });
        match out {
            Ok(CommandOutput::Packet(InboundPacket::CurrentTime(radio_unix))) => {
                if let Some(a) = self.active.as_mut() {
                    a.sync.last_clock_sync_at = Some(cx.clock.monotonic);
                }
                if cx.clock.unix.0 > radio_unix.saturating_add(CLOCK_DRIFT_SYNC_THRESHOLD_SECS) {
                    if in_sync_stage {
                        if let Some(run) =
                            self.active.as_mut().and_then(|a| a.sync.active_run_mut())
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
        if self.active.as_ref().is_some_and(|a| {
            matches!(
                a.sync.active_run().map(|r| &r.stage),
                Some(SyncRunStage::SyncingClockSetTime)
            )
        }) {
            return self.start_auto_add_config_stage(cx);
        }
        Ok(())
    }

    fn start_auto_add_config_stage(&mut self, cx: &mut Cx) -> AppRes {
        let should_query = self.active.as_ref().is_some_and(|a| {
            let supports = a.firmware_version >= AUTO_ADD_MIN_FIRMWARE_VERSION;
            let force = a.sync.active_run().is_some_and(|r| r.force_full_sync);
            supports && (!a.sync.auto_add_config_synced || force)
        });
        if !should_query {
            return self.start_export_private_key_stage(cx);
        }
        if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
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
        let Some(radio_id) = self.active.as_ref().and_then(|a| {
            matches!(
                a.sync.active_run().map(|r| &r.stage),
                Some(SyncRunStage::GettingAutoAddConfig)
            )
            .then_some(a.radio_id)
            .flatten()
        }) else {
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
                    if let Some(a) = self.active.as_mut() {
                        a.sync.auto_add_config_synced = true;
                    }
                    cx.fx
                        .push(EngineEffect::Push(crate::types::PushEvent::DirtyScopes(
                            DirtyScopes::DEVICES | DirtyScopes::SETTINGS,
                        )));
                }
            }
            Err(SessionError::FeatureDisabled) => {
                if let Some(a) = self.active.as_mut() {
                    a.sync.auto_add_config_synced = true;
                }
            }
            Err(SessionError::DeviceError { code })
                if code == ErrorCode::UnsupportedCommand.as_byte() =>
            {
                if let Some(a) = self.active.as_mut() {
                    a.sync.auto_add_config_synced = true;
                }
            }
            Ok(_) => mc1_log!(Level::WARN, "unexpected output for GetAutoAddConfig"),
            Err(err) => mc1_log!(Level::WARN, "GetAutoAddConfig failed", pub error = %err),
        }
        self.start_export_private_key_stage(cx)
    }

    fn start_export_private_key_stage(&mut self, cx: &mut Cx) -> AppRes {
        let needs_key = self
            .active
            .as_ref()
            .is_some_and(|a| a.radio_private_key.is_none() && !a.private_key_export_unsupported);
        if !needs_key {
            return self.start_contact_sync_stage(cx);
        }
        if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
            run.stage = SyncRunStage::ExportingPrivateKey;
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::SyncExportPrivateKey,
            Command::ExportPrivateKey,
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue ExportPrivateKey", pub error = %err);
            return self.start_contact_sync_stage(cx);
        }
        Ok(())
    }

    pub(crate) fn on_sync_export_private_key_finished(
        &mut self,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        self.on_export_private_key_finished(out, cx.fx)?;
        self.start_contact_sync_stage(cx)
    }

    pub(crate) fn load_and_sweep_blocked_names(&mut self, radio_id: RadioId) -> AppRes {
        let mut blocked = BTreeSet::new();
        for c in self
            .store
            .fetch_blocked_contacts_with_avatar_meta(radio_id.0)?
        {
            if !c.contact.name.is_empty() {
                blocked.insert(c.contact.name);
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
        if let Some(a) = self.active.as_mut() {
            a.sync.blocked_names = blocked;
        }
        Ok(())
    }

    pub(crate) fn handle_refresh_blocked_names(&mut self) -> AppRes {
        match self.active.as_ref().and_then(|a| a.radio_id) {
            Some(rid) => self.load_and_sweep_blocked_names(rid),
            None => Ok(()),
        }
    }

    pub(crate) fn end_sync_activity_once(&mut self, fx: &mut Fx) {
        if let Some(a) = self.active.as_mut()
            && std::mem::replace(&mut a.sync.sync_activity_active, false)
        {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::SyncActivityEnded,
            ));
        }
    }

    pub(crate) fn complete_active_sync(&mut self, cx: &mut Cx) -> AppRes {
        self.end_sync_activity_once(cx.fx);
        let Some((run, generation, device_id, radio_id, public_key, was_syncing)) =
            self.active.as_mut().and_then(|a| {
                let run = match std::mem::take(&mut a.sync.work) {
                    ActiveSyncWork::Ordinary(r) => r,
                    other => {
                        a.sync.work = other;
                        return None;
                    }
                };
                a.sync.suppress_notifications = false;
                Some((
                    run,
                    a.generation,
                    a.device_id,
                    a.radio_id,
                    a.public_key,
                    matches!(a.lifecycle, ConnectionLifecycle::Syncing),
                ))
            })
        else {
            return Ok(());
        };
        let Some(radio_id) = radio_id else {
            return Ok(());
        };
        let result = SyncResult {
            contacts: run.contacts_status,
            channels: run.channels_status,
            messages: run.messages_status,
            failed_channel_indices: run.failed_channel_indices,
        };
        let usable = result.is_connection_usable();
        let force_full_sync = run.force_full_sync;
        let is_auto_resync_retry = run.is_auto_resync_retry;
        cx.fx
            .push(EngineEffect::Push(crate::types::PushEvent::SyncCompleted {
                radio_id,
                result,
            }));
        if usable {
            if let Some(a) = self.active.as_mut() {
                a.sync.resync_budget = None;
            }
            if was_syncing && let (Some(device_id), Some(public_key)) = (device_id, public_key) {
                if let Some(a) = self.active.as_mut() {
                    a.lifecycle = ConnectionLifecycle::Ready;
                }
                cx.fx.push(EngineEffect::Push(
                    crate::types::PushEvent::ConnectionStateChanged(EngineConnectionState::Ready {
                        generation,
                        device_id,
                        radio_id,
                        public_key,
                    }),
                ));
                self.on_connection_ready_wake_send_queue(cx)?;
                self.emit_wifi_state_for_ready(radio_id, cx.fx);
            }
            self.maybe_start_auto_timezone_sync(cx)?;
        } else {
            let exhausted = self.active.as_mut().is_some_and(|a| {
                if !matches!(
                    a.lifecycle,
                    ConnectionLifecycle::Syncing | ConnectionLifecycle::Ready
                ) {
                    a.sync.resync_budget = None;
                    return false;
                }
                let retries_used = if is_auto_resync_retry {
                    a.sync
                        .resync_budget
                        .map_or(RESYNC_MAX_RETRY_ATTEMPTS, |b| b.retries_used)
                } else {
                    0
                };
                if is_auto_resync_retry && retries_used >= RESYNC_MAX_RETRY_ATTEMPTS {
                    a.sync.resync_budget = None;
                    return true;
                }
                a.sync.resync_budget = Some(AutoResyncState {
                    force_full_sync,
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
                    self.teardown_active_connection(true, false, cx.fx)?;
                    return Ok(());
                }
            }
        }
        self.maybe_rearm_or_fire_live_delta_sync(cx)
    }

    pub(crate) fn fire_due_sync_timers(&mut self, clock: EngineClock, fx: &mut Fx) -> AppRes {
        if self.active.as_ref().is_some_and(|a| {
            matches!(a.lifecycle, ConnectionLifecycle::Ready)
                && a.sync.is_idle()
                && a.sync
                    .message_drain_retry
                    .and_then(|(dl, _)| dl)
                    .is_some_and(|dl| clock.monotonic >= dl)
        }) {
            self.with_sq(clock, fx, |this, cx| this.fire_message_drain_retry(cx))?;
        }
        if let Some(force_full_sync) = self.active.as_mut().and_then(|a| {
            if !matches!(
                a.lifecycle,
                ConnectionLifecycle::Syncing | ConnectionLifecycle::Ready
            ) || !a.sync.is_idle()
            {
                return None;
            }
            let budget = a.sync.resync_budget.as_mut()?;
            if clock.monotonic < budget.next_retry_at? {
                return None;
            }
            budget.next_retry_at = None;
            budget.retries_used = budget.retries_used.saturating_add(1);
            Some(budget.force_full_sync)
        }) {
            return self.with_sq(clock, fx, |this, cx| {
                this.begin_ordinary_sync_internal(force_full_sync, false, true, cx)
            });
        }
        Ok(())
    }

    pub(crate) fn maybe_promote_waiting_ordinary_sync(&mut self, cx: &mut Cx) -> AppRes {
        if let Some(pending) = self
            .active
            .as_mut()
            .and_then(|a| a.sync.waiting_ordinary_sync.take())
        {
            return self.begin_ordinary_sync(
                pending.force_full_sync,
                pending.is_initial_connection,
                cx,
            );
        }
        self.maybe_rearm_or_fire_live_delta_sync(cx)
    }

    pub(crate) fn handle_foreground_sync_resume(
        &mut self,
        utc_offset_secs: Option<i32>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if let (Some(offset), Some(a)) = (utc_offset_secs, self.active.as_mut()) {
            a.utc_offset_secs = Some(offset);
        }
        self.with_sq(clock, fx, |this, cx| {
            if this.active.as_ref().is_some_and(|a| {
                matches!(a.lifecycle, ConnectionLifecycle::Ready)
                    && a.sync.is_idle()
                    && a.sync.is_clock_sync_due(cx.clock.monotonic)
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
