use crate::engine::AppEngine;
use crate::error::{AppRes, CmdOut, Cx, Fx};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::CommandOutput;
use crate::sync::SyncRunStage;
use crate::types::{DirtyScopes, EngineEffect, SyncPhaseStatus};
use mc1_codecs::{ChannelSlotIndex, RadioId};
use mc1_store::channel_slots::diff_channel_slots;
use mc1_store::mc1_log;
use meshcore::{ChannelInfo, Command, InboundPacket};
use std::collections::{BTreeSet, VecDeque};
use tracing::Level;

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
    error_indices: Vec<u8>,
}

fn progress_mut(active: &mut crate::engine::ActiveConnection) -> Option<&mut ChannelSyncProgress> {
    match &mut active.sync.active_run_mut()?.stage {
        SyncRunStage::SyncingChannels(p) => Some(p),
        _ => None,
    }
}

impl AppEngine {
    pub(crate) fn start_channel_sync_stage(&mut self, cx: &mut Cx) -> AppRes {
        let Some(max_channels) = self
            .active
            .as_ref()
            .and_then(|a| a.radio_id.map(|_| a.max_channels))
        else {
            return Ok(());
        };
        if max_channels == 0 {
            if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
                run.channels_status = SyncPhaseStatus::Skipped;
            }
            return self.start_message_polling_stage(cx);
        }
        let progress = ChannelSyncProgress {
            max_channels,
            queue: (0..max_channels).collect(),
            ..Default::default()
        };
        if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
            run.stage = SyncRunStage::SyncingChannels(Box::new(progress));
        }
        self.dispatch_next_serial_channel(cx)
    }

    pub(crate) fn on_get_channel_single_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let Some(index) = self
            .active
            .as_mut()
            .and_then(|a| progress_mut(a)?.active_slot.take())
        else {
            return Ok(());
        };
        match out {
            Ok(CommandOutput::Packet(InboundPacket::ChannelInfo(info))) => {
                if let Some(p) = self.active.as_mut().and_then(progress_mut) {
                    if is_channel_configured(&info) {
                        p.configured.push(info);
                    } else {
                        p.unconfigured.push(ChannelSlotIndex(info.index));
                    }
                }
                self.dispatch_next_serial_channel(cx)
            }
            Err(
                SessionError::NotConnected | SessionError::ConnectionLost | SessionError::Cancelled,
            ) => self.fail_channel_progress(index, cx),
            Ok(_) | Err(_) => {
                if let Some(p) = self.active.as_mut().and_then(progress_mut) {
                    p.error_indices.push(index);
                }
                self.dispatch_next_serial_channel(cx)
            }
        }
    }

    fn fail_channel_progress(&mut self, index: u8, cx: &mut Cx) -> AppRes {
        if let Some(p) = self.active.as_mut().and_then(progress_mut) {
            p.active_slot = None;
            p.error_indices.push(index);
            p.error_indices.extend(p.queue.drain(..));
        }
        self.finish_channel_progress(cx)
    }

    fn dispatch_next_serial_channel(&mut self, cx: &mut Cx) -> AppRes {
        let Some(index) = self.active.as_mut().and_then(|a| {
            let p = progress_mut(a)?;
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
            return self.fail_channel_progress(index, cx);
        }
        Ok(())
    }

    fn finish_channel_progress(&mut self, cx: &mut Cx) -> AppRes {
        let Some((radio_id, progress)) = self.active.as_mut().and_then(|a| {
            let rid = a.radio_id?;
            let run = a.sync.active_run_mut()?;
            let prog = match std::mem::replace(&mut run.stage, SyncRunStage::StartingAutoFetch) {
                SyncRunStage::SyncingChannels(p) => *p,
                other => {
                    run.stage = other;
                    return None;
                }
            };
            Some((rid, prog))
        }) else {
            return Ok(());
        };
        let commit_ok = self
            .commit_channel_observation(radio_id, &progress, cx.fx)
            .inspect_err(
                |err| mc1_log!(Level::WARN, "channel sync commit failed", pub error = %err),
            )
            .is_ok();
        if let Some(run) = self.active.as_mut().and_then(|a| a.sync.active_run_mut()) {
            run.channels_status = if commit_ok && progress.error_indices.is_empty() {
                SyncPhaseStatus::Clean
            } else {
                SyncPhaseStatus::Failed
            };
            run.failed_channel_indices = progress.error_indices;
        }
        self.start_message_polling_stage(cx)
    }

    fn commit_channel_observation(
        &mut self,
        radio_id: RadioId,
        progress: &ChannelSyncProgress,
        fx: &mut Fx,
    ) -> AppRes {
        let prune_beyond = progress
            .error_indices
            .is_empty()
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
        if !plan.occupant_changed_slots.is_empty() {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ChannelSlotOccupantsChanged {
                    radio_id,
                    changed_slots: plan.occupant_changed_slots,
                },
            ));
        } else if !plan.upserts.is_empty() || !plan.deletions.is_empty() {
            fx.push(EngineEffect::Push(crate::types::PushEvent::DirtyScopes(
                DirtyScopes::CHANNELS,
            )));
        }
        Ok(())
    }
}
