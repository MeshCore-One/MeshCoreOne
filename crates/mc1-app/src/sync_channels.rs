use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::CommandOutput;
use crate::sync::{ActiveSyncRun, ActiveSyncWork, SyncRunStage, SyncState};
use crate::types::{
    DirtyScopes, EngineEffect, RESYNC_MAX_RETRY_ATTEMPTS, RESYNC_RETRY_INTERVAL_MS, SyncPhaseStatus,
};
use mc1_codecs::{ChannelSlotIndex, MonotonicMillis, RadioId};
use mc1_store::channel_slots::diff_channel_slots;
use mc1_store::mc1_log;
use meshcore::{ChannelInfo, Command, InboundPacket};
use std::collections::{BTreeSet, VecDeque};
use tracing::Level;

impl SyncState {
    pub(crate) fn is_channel_sync_in_flight(&self) -> bool {
        matches!(
            &self.work,
            ActiveSyncWork::ChannelRetry(_)
                | ActiveSyncWork::Ordinary(ActiveSyncRun {
                    stage: SyncRunStage::SyncingClockGetTime
                        | SyncRunStage::SyncingClockSetTime
                        | SyncRunStage::GettingAutoAddConfig
                        | SyncRunStage::ExportingPrivateKey
                        | SyncRunStage::SyncingContacts
                        | SyncRunStage::SyncingChannels(_),
                    ..
                })
        )
    }
}

pub fn is_channel_configured(info: &ChannelInfo) -> bool {
    info.name.as_bytes().first().copied().unwrap_or(0) != 0
}

#[derive(Default)]
pub(crate) struct ChannelSyncProgress {
    max_channels: u8,
    queue: VecDeque<u8>,
    active_slot: Option<u8>,
    configured: Vec<ChannelInfo>,
    unconfigured: Vec<ChannelSlotIndex>,
    had_error: bool,
}

impl AppEngine {
    pub(crate) fn start_channel_sync_stage(&mut self, cx: &mut Cx) -> AppRes {
        let Some(max_channels) = self.session().map(|s| s.max_channels) else {
            return Ok(());
        };
        if max_channels == 0 {
            if let Some(s) = self.session_mut()
                && let Some(run) = s.sync.active_run_mut()
            {
                run.channels_status = SyncPhaseStatus::Skipped;
            }
            return self.start_message_polling_stage(cx);
        }
        let progress = ChannelSyncProgress {
            max_channels,
            queue: (0..max_channels).collect(),
            ..Default::default()
        };
        if let Some(s) = self.session_mut()
            && let Some(run) = s.sync.active_run_mut()
        {
            run.stage = SyncRunStage::SyncingChannels(Box::new(progress));
        }
        self.dispatch_next_serial_channel(cx)
    }

    pub(crate) fn start_channel_sync_retry(&mut self, cx: &mut Cx) -> AppRes {
        let Some((max_channels, queue)) = self.session().and_then(|s| {
            if !s.is_ready() {
                return None;
            }
            let queue: VecDeque<u8> = (0..s.max_channels)
                .filter(|idx| !s.verified_slots.contains(idx))
                .collect();
            Some((s.max_channels, queue))
        }) else {
            return Ok(());
        };
        if queue.is_empty() {
            if let Some(s) = self.session_mut() {
                s.sync.channel_sync_retry = None;
            }
            return Ok(());
        }
        let progress = ChannelSyncProgress {
            max_channels,
            queue,
            ..Default::default()
        };
        if let Some(s) = self.session_mut() {
            s.sync.suppress_notifications = true;
            s.sync.sync_activity_active = true;
            s.sync.work = ActiveSyncWork::ChannelRetry(Box::new(progress));
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::SyncActivityStarted,
        ));
        self.dispatch_next_serial_channel(cx)
    }

    pub(crate) fn on_get_channel_single_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        if self
            .session_mut()
            .and_then(|s| s.sync.channel_progress_mut()?.active_slot.take())
            .is_none()
        {
            return Ok(());
        }
        match out {
            Ok(CommandOutput::Packet(InboundPacket::ChannelInfo(info))) => {
                if let Some(s) = self.session_mut()
                    && let Some(p) = s.sync.channel_progress_mut()
                {
                    if is_channel_configured(&info) {
                        p.configured.push(info);
                    } else {
                        p.unconfigured.push(ChannelSlotIndex(info.index));
                    }
                }
                self.dispatch_next_serial_channel(cx)
            }
            Err(
                SessionError::Timeout
                | SessionError::WriteFailed(_)
                | SessionError::NotConnected
                | SessionError::ConnectionLost
                | SessionError::Cancelled,
            ) => self.fail_channel_progress(cx),
            Ok(_) | Err(_) => {
                if let Some(s) = self.session_mut()
                    && let Some(p) = s.sync.channel_progress_mut()
                {
                    p.had_error = true;
                }
                self.dispatch_next_serial_channel(cx)
            }
        }
    }

    fn fail_channel_progress(&mut self, cx: &mut Cx) -> AppRes {
        if let Some(s) = self.session_mut()
            && let Some(p) = s.sync.channel_progress_mut()
        {
            p.active_slot = None;
            p.had_error = true;
            p.queue.clear();
        }
        self.finish_channel_progress(cx)
    }

    fn dispatch_next_serial_channel(&mut self, cx: &mut Cx) -> AppRes {
        let Some(index) = self.session_mut().and_then(|s| {
            let p = s.sync.channel_progress_mut()?;
            let idx = p.queue.pop_front()?;
            p.active_slot = Some(idx);
            Some(idx)
        }) else {
            return self.finish_channel_progress(cx);
        };
        if let Err(err) = self.enqueue_command_into(
            CommandTag::GetChannelSingle,
            Command::GetChannel { index },
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(Level::WARN, "failed to enqueue GetChannel", pub error = %err);
            return self.fail_channel_progress(cx);
        }
        Ok(())
    }

    fn finish_channel_progress(&mut self, cx: &mut Cx) -> AppRes {
        let taken = self.session_mut().and_then(|s| {
            let rid = s.radio_id;
            match &mut s.sync.work {
                ActiveSyncWork::Ordinary(run) => {
                    let prog = match std::mem::replace(
                        &mut run.stage,
                        SyncRunStage::PollingMessages {
                            anchor: cx.clock.unix,
                        },
                    ) {
                        SyncRunStage::SyncingChannels(p) => *p,
                        other => {
                            run.stage = other;
                            return None;
                        }
                    };
                    Some((rid, prog, false))
                }
                ActiveSyncWork::ChannelRetry(_) => {
                    let ActiveSyncWork::ChannelRetry(p) =
                        std::mem::replace(&mut s.sync.work, ActiveSyncWork::Idle)
                    else {
                        return None;
                    };
                    Some((rid, *p, true))
                }
                _ => None,
            }
        });
        let Some((radio_id, progress, is_retry)) = taken else {
            return Ok(());
        };
        let commit_ok = self
            .commit_channel_observation(radio_id, &progress, cx.fx)
            .inspect_err(
                |err| mc1_log!(Level::WARN, "channel sync commit failed", pub error = %err),
            )
            .is_ok();
        let clean = commit_ok && !progress.had_error;
        if is_retry {
            self.end_sync_activity_once(cx.fx);
            if let Some(s) = self.session_for_mut(radio_id) {
                s.sync.suppress_notifications = false;
                if clean {
                    s.sync.channel_sync_retry = None;
                } else if let Some(budget) = s.sync.channel_sync_retry.as_mut() {
                    if budget.retries_used >= RESYNC_MAX_RETRY_ATTEMPTS {
                        s.sync.channel_sync_retry = None;
                    } else {
                        budget.next_retry_at = Some(MonotonicMillis(
                            cx.clock
                                .monotonic
                                .0
                                .saturating_add(RESYNC_RETRY_INTERVAL_MS),
                        ));
                    }
                }
            }
            self.try_start_next_channel_send(cx)?;
            return self.maybe_promote_waiting_ordinary_sync(cx);
        }
        let failed_indices: Vec<u8> = if clean {
            Vec::new()
        } else {
            self.session_for(radio_id).map_or_else(Vec::new, |s| {
                (0..progress.max_channels)
                    .filter(|idx| !s.verified_slots.contains(idx))
                    .collect()
            })
        };
        if let Some(s) = self.session_for_mut(radio_id)
            && let Some(run) = s.sync.active_run_mut()
        {
            run.channels_status = if clean {
                SyncPhaseStatus::Clean
            } else {
                SyncPhaseStatus::Failed
            };
            run.failed_channel_indices = failed_indices;
        }
        self.start_message_polling_stage(cx)
    }

    fn commit_channel_observation(
        &mut self,
        radio_id: RadioId,
        progress: &ChannelSyncProgress,
        fx: &mut Fx,
    ) -> AppRes {
        let all_slots_verified = self.session_for(radio_id).is_some_and(|s| {
            (0..progress.max_channels).all(|idx| {
                s.verified_slots.contains(&idx)
                    || progress.configured.iter().any(|c| c.index == idx)
                    || progress.unconfigured.contains(&ChannelSlotIndex(idx))
            })
        });
        let prune_beyond = (!progress.had_error && all_slots_verified)
            .then_some(ChannelSlotIndex(progress.max_channels));
        if prune_beyond.is_none()
            && progress.configured.is_empty()
            && progress.unconfigured.is_empty()
        {
            return Ok(());
        }
        let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
        let prior_slots: BTreeSet<_> = prior.iter().map(|p| p.slot).collect();
        let relevant_unconfigured: Vec<_> = progress
            .unconfigured
            .iter()
            .copied()
            .filter(|slot| prior_slots.contains(slot))
            .collect();
        let plan = diff_channel_slots(
            &prior,
            &progress.configured,
            &relevant_unconfigured,
            prune_beyond,
        );
        let updated_slots = self
            .store
            .apply_channel_batch_sync_plan(radio_id.0, &plan)?;
        self.refresh_rx_log_channels_and_reprocess(radio_id, &updated_slots, fx)?;
        if let Some(s) = self.session_for_mut(radio_id) {
            for info in &progress.configured {
                s.verified_slots.insert(info.index);
            }
            for slot in &progress.unconfigured {
                s.verified_slots.insert(slot.0);
            }
        }
        if !plan.occupant_changed_slots.is_empty() {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ChannelSlotOccupantsChanged {
                    radio_id,
                    changed_slots: plan.occupant_changed_slots,
                },
            ));
        } else if !plan.upserts.is_empty() || !plan.deletions.is_empty() {
            fx.push(EngineEffect::Dirty(DirtyScopes::CHANNELS));
        }
        for slot in &progress.unconfigured {
            self.store
                .clear_unassigned_channel_messages(radio_id.0, slot.0)?;
        }
        if let Some(limit) = prune_beyond {
            for slot in self.store.fetch_unassigned_channel_slots(radio_id.0)? {
                if slot >= limit.0 {
                    self.store
                        .clear_unassigned_channel_messages(radio_id.0, slot)?;
                }
            }
        }
        for info in &progress.configured {
            let channel_id = updated_slots
                .iter()
                .find(|s| s.slot.0 == info.index)
                .map(|s| s.id.0)
                .or_else(|| {
                    self.store
                        .fetch_channel_id_for_slot(radio_id.0, info.index)
                        .ok()
                        .flatten()
                });
            if let Some(channel_id) = channel_id {
                self.promote_unassigned_channel_messages(radio_id, info.index, channel_id, fx)?;
            }
        }
        Ok(())
    }
}
