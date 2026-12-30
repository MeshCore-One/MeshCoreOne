use crate::engine::AppEngine;
use crate::error::{AppEngineError, AppRes, CmdOut, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::types::{DirtyScopes, EngineClock, EngineEffect, PairingOutcome};
use mc1_codecs::RadioId;
use mc1_store::mc1_log;
use meshcore::Command;
use std::collections::VecDeque;
use tracing::Level;

impl AppEngine {
    pub(crate) fn handle_begin_radio_erase(
        &mut self,
        radio_id: RadioId,
        is_factory_reset: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let _device =
            self.store
                .fetch_device_by_radio_id(radio_id.0)?
                .ok_or(AppEngineError::Storage(
                    mc1_store::StorageError::DeviceNotFound,
                ))?;
        let is_active = self.session_for(radio_id).is_some();
        if is_active {
            self.with_sq(clock, fx, |this, cx| {
                this.abort_all_remote_ops_for_switchover_or_erase(OpError::Cancelled, cx)?;
                this.abort_settings_for_switchover_or_erase(false, true, cx)?;
                this.end_sync_activity_once(cx.fx);
                if let Some(s) = this.session_for_mut(radio_id) {
                    let sync_cancels = s
                        .link
                        .cancel_matching(CommandTag::is_sync_command, cx.clock);
                    cx.sq.extend(sync_cancels);
                    s.sync.work = crate::sync::ActiveSyncWork::Idle;
                    s.sync.waiting_ordinary_sync = false;
                    s.sync.resync_budget = None;
                    s.sync.suppress_notifications = false;
                    let _ = s.link.set_auto_fetch(false, cx.clock.monotonic);
                }
                Ok(())
            })?;
        }
        let target = self.store.begin_radio_erase(radio_id.0, is_factory_reset)?;
        if is_active && let Some(s) = self.session_for_mut(radio_id) {
            s.erase_in_progress = true;
        }
        if is_factory_reset && is_active {
            let mut sq = VecDeque::new();
            match self.enqueue_command_into(
                CommandTag::RadioEraseFactoryReset { radio_id },
                Command::FactoryReset,
                clock,
                &mut sq,
            ) {
                Ok(handle) => {
                    if let Some(s) = self.session_for_mut(radio_id) {
                        s.awaiting_factory_reset = Some((target.bluetooth_address, handle));
                    }
                    self.drain_link_queue(sq, clock, fx)?;
                }
                Err(err) => {
                    mc1_log!(Level::WARN, "failed to enqueue FactoryReset", pub error = %err);
                    self.store.cancel_radio_erase(radio_id.0)?;
                    self.restore_active_after_cancelled_erase(radio_id, clock, fx)?;
                    fx.push(EngineEffect::Push(
                        crate::types::PushEvent::RadioEraseDeferred { radio_id },
                    ));
                }
            }
            return Ok(());
        }
        fx.push(EngineEffect::Transport(
            crate::types::TransportDirective::RemovePairing {
                radio_id,
                bluetooth_address: target.bluetooth_address,
            },
        ));
        Ok(())
    }

    pub(crate) fn on_factory_reset_finished(
        &mut self,
        radio_id: RadioId,
        out: CmdOut,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((bluetooth_address, _)) = self
            .session_for_mut(radio_id)
            .and_then(|s| s.awaiting_factory_reset.take())
        else {
            return Ok(());
        };
        if out.is_ok() {
            fx.push(EngineEffect::Transport(
                crate::types::TransportDirective::RemovePairing {
                    radio_id,
                    bluetooth_address,
                },
            ));
        } else {
            if let Err(err) = out {
                mc1_log!(Level::WARN, "FactoryReset did not succeed; aborting local erase", pub error = %err);
            }
            self.store.cancel_radio_erase(radio_id.0)?;
            self.restore_active_after_cancelled_erase(radio_id, clock, fx)?;
            fx.push(EngineEffect::Push(
                crate::types::PushEvent::RadioEraseDeferred { radio_id },
            ));
        }
        Ok(())
    }

    fn restore_active_after_cancelled_erase(
        &mut self,
        radio_id: RadioId,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let Some((is_syncing, is_ready)) = self.session_for_mut(radio_id).map(|s| {
            s.erase_in_progress = false;
            (s.is_syncing(), s.is_ready())
        }) else {
            return Ok(());
        };
        if is_syncing {
            self.with_sq(clock, fx, |this, cx| {
                this.start_established_session(radio_id, cx)
            })?;
        } else if is_ready {
            self.with_sq(clock, fx, |this, cx| {
                if let Some(s) = this.session_for_mut(radio_id) {
                    let eff = s.link.set_auto_fetch(true, cx.clock.monotonic);
                    cx.sq.extend(eff);
                }
                this.try_start_dm_sends(cx)?;
                this.try_start_one_room_send(cx)?;
                this.try_start_next_channel_send(cx)
            })?;
        }
        Ok(())
    }

    pub(crate) fn handle_pairing_removed(
        &mut self,
        radio_id: RadioId,
        outcome: PairingOutcome,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if let Some(s) = self.session_for_mut(radio_id) {
            s.awaiting_factory_reset = None;
        }
        let row = self
            .store
            .fetch_pending_radio_erases()?
            .into_iter()
            .find(|r| r.radio_id == radio_id.0);
        match outcome {
            PairingOutcome::Cancelled => {
                if row
                    .as_ref()
                    .is_some_and(|r| r.is_factory_reset == Some(false))
                {
                    self.store.cancel_radio_erase(radio_id.0)?;
                    self.restore_active_after_cancelled_erase(radio_id, clock, fx)?;
                } else if row.is_some() {
                    fx.push(EngineEffect::Push(
                        crate::types::PushEvent::RadioEraseDeferred { radio_id },
                    ));
                }
            }
            PairingOutcome::Removed => {
                if self.session_for(radio_id).is_some() {
                    self.teardown_active_connection(true, false, None, fx)?;
                }
                self.clear_runtime_caches_for_radio(radio_id);
                let orphans = self.store.complete_radio_erase(radio_id.0)?;
                self.delete_orphaned_secrets(&orphans);
                fx.push(EngineEffect::Dirty(DirtyScopes::ALL));
            }
            PairingOutcome::Failed => {
                if row.is_some() {
                    fx.push(EngineEffect::Push(
                        crate::types::PushEvent::RadioEraseDeferred { radio_id },
                    ));
                }
            }
        }
        Ok(())
    }

    pub(crate) fn handle_resume_pending_radio_erases(
        &mut self,
        pairing_ready: bool,
        fx: &mut Fx,
    ) -> AppRes {
        for row in self.store.fetch_pending_radio_erases()? {
            let radio_id = RadioId(row.radio_id);
            fx.push(if !pairing_ready {
                EngineEffect::Push(crate::types::PushEvent::RadioEraseDeferred { radio_id })
            } else {
                EngineEffect::Transport(crate::types::TransportDirective::RemovePairing {
                    radio_id,
                    bluetooth_address: row.bluetooth_address,
                })
            });
        }
        Ok(())
    }
}
