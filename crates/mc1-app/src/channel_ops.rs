use crate::engine::AppEngine;
use crate::error::{AppRes, Cx, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::local_radio_ops::{LocalRadioOp, RadioCommandOutput, emit_rc_err};
use crate::secret_store::RemoteOpId;
use crate::settings::{map_enqueue_err, truncate_node_name};
use crate::types::{DirtyScopes, EngineClock, EngineEffect};
use mc1_codecs::{ChannelSlotIndex, RadioId};
use mc1_store::channel_slots::{ChannelBatchSyncPlan, diff_channel_slots};
use mc1_store::codec::uuid_v4::UuidBytes;
use meshcore::{ChannelInfo, Command, Secret};
use std::collections::{BTreeSet, VecDeque};

impl AppEngine {
    pub(crate) fn handle_channel_write(
        &mut self,
        op_id: RemoteOpId,
        index: u8,
        set: Option<(String, Secret<[u8; 16]>)>,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((radio_id, max_ch)) = self.ready_radio_id_and_max_channels() else {
            return emit_rc_err(fx, op_id, OpError::NotConnected);
        };
        if max_ch > 0 && index >= max_ch {
            return emit_rc_err(fx, op_id, OpError::InvalidInput);
        }
        let (name, secret, op) = match set {
            Some((name, secret)) => {
                let name = truncate_node_name(&name);
                if name.is_empty() {
                    return emit_rc_err(fx, op_id, OpError::InvalidInput);
                }
                (
                    name.clone(),
                    secret.clone(),
                    LocalRadioOp::SetChannel {
                        radio_id,
                        index,
                        name,
                        secret,
                    },
                )
            }
            None => (
                String::new(),
                Secret::new([0u8; 16]),
                LocalRadioOp::ClearChannel { radio_id, index },
            ),
        };
        self.enqueue_local_radio_op(
            op_id,
            Command::SetChannel {
                index,
                name,
                secret,
            },
            op,
            clock,
            fx,
        )
    }

    pub(crate) fn handle_delete_channel(
        &mut self,
        op_id: RemoteOpId,
        radio_id: RadioId,
        channel_id: UuidBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if self.has_active_op(op_id) {
            return emit_rc_err(fx, op_id, OpError::Cancelled);
        }
        let Some(_) = self
            .store
            .fetch_channel_by_id(channel_id)?
            .filter(|c| c.radio_id == radio_id.0)
        else {
            fx.push(EngineEffect::Op(
                crate::types::OpCompletion::RadioCommandCompleted {
                    op_id,
                    result: Ok(RadioCommandOutput::Unit),
                },
            ));
            return Ok(());
        };
        let mut slots: VecDeque<u8> = self
            .store
            .fetch_slots_for_channel(radio_id.0, channel_id)?
            .into();
        let Some(current_slot) = slots.pop_front() else {
            if self.session().is_some() {
                let purge_fx = self.purge_sends(
                    crate::send_queue::SendPurgeFilter::ChannelConversation {
                        radio_id,
                        channel_id,
                    },
                    clock,
                )?;
                fx.extend(purge_fx);
            }
            let _ = self.store.delete_channel(channel_id)?;
            if self.session_for(radio_id).is_some() {
                let updated = self.store.fetch_persisted_channel_slots(radio_id.0)?;
                if let Some(s) = self.session_for_mut(radio_id) {
                    s.rx_log.set_channels_from_slots(&updated);
                }
            }
            fx.push(EngineEffect::Dirty(
                DirtyScopes::MESSAGES | DirtyScopes::CHANNELS | DirtyScopes::RX_LOG,
            ));
            fx.push(EngineEffect::Op(
                crate::types::OpCompletion::RadioCommandCompleted {
                    op_id,
                    result: Ok(RadioCommandOutput::Unit),
                },
            ));
            return Ok(());
        };
        let Some((active_radio_id, _)) = self.ready_radio_id_and_max_channels() else {
            return emit_rc_err(fx, op_id, OpError::NotConnected);
        };
        if active_radio_id != radio_id {
            return emit_rc_err(fx, op_id, OpError::NotConnected);
        }
        self.enqueue_local_radio_op(
            op_id,
            Command::SetChannel {
                index: current_slot,
                name: String::new(),
                secret: Secret::new([0u8; 16]),
            },
            LocalRadioOp::DeleteChannel {
                radio_id,
                channel_id,
                current_slot,
                remaining_slots: slots,
                cleared_slots: BTreeSet::new(),
            },
            clock,
            fx,
        )
    }

    pub(crate) fn finish_set_channel(
        &mut self,
        radio_id: RadioId,
        index: u8,
        name: String,
        secret: Secret<[u8; 16]>,
        cx: &mut Cx,
    ) -> AppRes<Result<RadioCommandOutput, OpError>> {
        self.commit_written_channel_slot(
            radio_id,
            ChannelInfo {
                index,
                name,
                secret,
            },
            true,
            cx.fx,
        )?;
        self.try_start_next_channel_send(cx)?;
        Ok(Ok(RadioCommandOutput::Unit))
    }

    pub(crate) fn finish_clear_channel(
        &mut self,
        radio_id: RadioId,
        index: u8,
        cx: &mut Cx,
    ) -> AppRes<Result<RadioCommandOutput, OpError>> {
        self.store
            .clear_unassigned_channel_messages(radio_id.0, index)?;
        let prior_channel_id = self.store.fetch_channel_id_for_slot(radio_id.0, index)?;
        let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
        let batch = diff_channel_slots(&prior, &[], &[ChannelSlotIndex(index)], None);
        self.apply_channel_slot_batch(radio_id, &batch, true, cx.fx)?;
        if let Some(s) = self.session_for_mut(radio_id) {
            s.verified_slots.insert(index);
        }
        if let Some(channel_id) = prior_channel_id
            && self
                .store
                .fetch_slots_for_channel(radio_id.0, channel_id)?
                .is_empty()
        {
            self.purge_sends_into(
                crate::send_queue::SendPurgeFilter::ChannelConversation {
                    radio_id,
                    channel_id,
                },
                cx,
            )?;
            let _ = self.store.delete_channel(channel_id)?;
            let updated = self.store.fetch_persisted_channel_slots(radio_id.0)?;
            if let Some(s) = self.session_for_mut(radio_id) {
                s.rx_log.set_channels_from_slots(&updated);
            }
            cx.fx.push(EngineEffect::Dirty(
                DirtyScopes::MESSAGES | DirtyScopes::CHANNELS | DirtyScopes::RX_LOG,
            ));
        }
        self.try_start_next_channel_send(cx)?;
        Ok(Ok(RadioCommandOutput::Unit))
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn finish_delete_channel_step(
        &mut self,
        op_id: RemoteOpId,
        radio_id: RadioId,
        channel_id: UuidBytes,
        current_slot: u8,
        mut remaining_slots: VecDeque<u8>,
        mut cleared_slots: BTreeSet<ChannelSlotIndex>,
        cx: &mut Cx,
    ) -> AppRes {
        self.store
            .clear_unassigned_channel_messages(radio_id.0, current_slot)?;
        let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
        let batch = diff_channel_slots(&prior, &[], &[ChannelSlotIndex(current_slot)], None);
        let updated = self
            .store
            .apply_channel_batch_sync_plan(radio_id.0, &batch)?;
        if let Some(s) = self.session_for_mut(radio_id) {
            s.verified_slots.insert(current_slot);
            s.rx_log.set_channels_from_slots(&updated);
        }
        cleared_slots.insert(ChannelSlotIndex(current_slot));
        if let Some(next_slot) = remaining_slots.pop_front() {
            match self.enqueue_command_into(
                CommandTag::LocalRadioOp(op_id),
                Command::SetChannel {
                    index: next_slot,
                    name: String::new(),
                    secret: Secret::new([0u8; 16]),
                },
                cx.clock,
                cx.sq,
            ) {
                Ok(handle) => {
                    if let Some(s) = self.session_mut() {
                        s.settings.local_ops.insert(
                            op_id,
                            (
                                handle,
                                LocalRadioOp::DeleteChannel {
                                    radio_id,
                                    channel_id,
                                    current_slot: next_slot,
                                    remaining_slots,
                                    cleared_slots,
                                },
                            ),
                        );
                    }
                    return Ok(());
                }
                Err(err) => {
                    cx.fx.push(EngineEffect::Push(
                        crate::types::PushEvent::ChannelSlotOccupantsChanged {
                            radio_id,
                            changed_slots: cleared_slots,
                        },
                    ));
                    return emit_rc_err(cx.fx, op_id, map_enqueue_err(err));
                }
            }
        }
        self.purge_sends_into(
            crate::send_queue::SendPurgeFilter::ChannelConversation {
                radio_id,
                channel_id,
            },
            cx,
        )?;
        let _ = self.store.delete_channel(channel_id)?;
        let updated = self.store.fetch_persisted_channel_slots(radio_id.0)?;
        if let Some(s) = self.session_for_mut(radio_id) {
            s.rx_log.set_channels_from_slots(&updated);
        }
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::ChannelSlotOccupantsChanged {
                radio_id,
                changed_slots: cleared_slots,
            },
        ));
        cx.fx.push(EngineEffect::Dirty(
            DirtyScopes::MESSAGES | DirtyScopes::CHANNELS | DirtyScopes::RX_LOG,
        ));
        self.try_start_next_channel_send(cx)?;
        cx.fx.push(EngineEffect::Op(
            crate::types::OpCompletion::RadioCommandCompleted {
                op_id,
                result: Ok(RadioCommandOutput::Unit),
            },
        ));
        Ok(())
    }

    fn apply_channel_slot_batch(
        &mut self,
        radio_id: RadioId,
        batch: &ChannelBatchSyncPlan,
        refresh_rx_log: bool,
        fx: &mut Fx,
    ) -> AppRes {
        let updated = self
            .store
            .apply_channel_batch_sync_plan(radio_id.0, batch)?;
        if refresh_rx_log {
            self.refresh_rx_log_channels_and_reprocess(radio_id, &updated, fx)?;
        }
        if !batch.occupant_changed_slots.is_empty() {
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::ChannelSlotOccupantsChanged {
                    radio_id,
                    changed_slots: batch.occupant_changed_slots.clone(),
                },
            ));
        } else if !batch.deletions.is_empty() || !batch.upserts.is_empty() {
            fx.push(EngineEffect::Dirty(DirtyScopes::CHANNELS));
        }
        Ok(())
    }

    pub(crate) fn commit_written_channel_slot(
        &mut self,
        radio_id: RadioId,
        info: ChannelInfo,
        refresh_rx_log: bool,
        fx: &mut Fx,
    ) -> AppRes {
        let slot_index = info.index;
        self.store
            .clear_unassigned_channel_messages(radio_id.0, slot_index)?;
        let prior = self.store.fetch_persisted_channel_slots(radio_id.0)?;
        let batch = diff_channel_slots(&prior, &[info], &[], None);
        self.apply_channel_slot_batch(radio_id, &batch, refresh_rx_log, fx)?;
        if let Some(s) = self.session_for_mut(radio_id) {
            s.verified_slots.insert(slot_index);
        }
        Ok(())
    }
}
