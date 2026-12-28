use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppEngineError, AppRes, CmdOut, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::types::{DirtyScopes, EngineClock, EngineEffect, PairingOutcome};
use mc1_codecs::{DeviceId, PublicKey, RadioId};
use mc1_store::mc1_log;
use meshcore::Command;
use std::collections::VecDeque;
use tracing::Level;

impl AppEngine {
    pub(crate) fn handle_begin_radio_erase(
        &mut self,
        device_id: DeviceId,
        radio_id: RadioId,
        is_factory_reset: bool,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let device = self
            .store
            .fetch_device_by_id(device_id.0)?
            .filter(|d| d.radio_id == radio_id.0)
            .ok_or(AppEngineError::Storage(
                mc1_store::StorageError::DeviceNotFound,
            ))?;
        let is_active = self
            .active
            .as_ref()
            .is_some_and(|a| a.radio_id == Some(radio_id));
        if is_active {
            self.with_sq(clock, fx, |this, cx| {
                let had_node_config_import = this.is_node_config_import_running();
                this.abort_all_remote_ops_for_switchover_or_erase(OpError::Cancelled, cx)?;
                this.abort_settings_for_switchover_or_erase(false, true, cx)?;
                this.end_sync_activity_once(cx.fx);
                if let Some(a) = this.active.as_mut() {
                    if matches!(
                        &a.lifecycle,
                        ConnectionLifecycle::Switchover(sw)
                            if matches!(
                                sw.stage,
                                crate::identity::IdentitySwitchoverStage::WaitingContactQuiet { .. }
                            )
                    ) {
                        a.lifecycle = ConnectionLifecycle::Syncing;
                        if !had_node_config_import {
                            cx.fx.push(EngineEffect::Push(
                                crate::types::PushEvent::IdentityImportFailed(
                                    crate::types::IdentityReceiptFailure::IdentityImportFailed,
                                ),
                            ));
                        }
                    }
                    let sync_cancels = a
                        .link
                        .cancel_matching(CommandTag::is_sync_command, cx.clock.monotonic);
                    cx.sq.extend(sync_cancels);
                    a.sync.work = crate::sync::ActiveSyncWork::Idle;
                    a.sync.waiting_ordinary_sync = false;
                    a.sync.resync_budget = None;
                    a.sync.message_drain_retry = None;
                    a.sync.suppress_notifications = false;
                    let _ = a.link.set_auto_fetch(false, cx.clock.monotonic);
                }
                Ok(())
            })?;
        }
        let target = self.store.begin_radio_erase(&device, is_factory_reset)?;
        if is_active && let Some(a) = self.active.as_mut() {
            a.erase_in_progress = true;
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
                    if let Some(a) = self.active.as_mut() {
                        a.awaiting_factory_reset = Some((target.pairing_id, handle));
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
                pairing_id: target.pairing_id,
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
        let Some((pairing_id, _)) = self
            .active
            .as_mut()
            .filter(|a| a.radio_id == Some(radio_id))
            .and_then(|a| a.awaiting_factory_reset.take())
        else {
            return Ok(());
        };
        if out.is_ok() {
            fx.push(EngineEffect::Transport(
                crate::types::TransportDirective::RemovePairing {
                    radio_id,
                    pairing_id,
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
        let Some((is_syncing, is_ready)) = self
            .active
            .as_mut()
            .filter(|a| a.radio_id == Some(radio_id))
            .map(|a| {
                a.erase_in_progress = false;
                (
                    matches!(a.lifecycle, ConnectionLifecycle::Syncing),
                    matches!(a.lifecycle, ConnectionLifecycle::Ready),
                )
            })
        else {
            return Ok(());
        };
        if is_syncing {
            self.with_sq(clock, fx, |this, cx| {
                this.start_established_session(radio_id, cx)
            })?;
        } else if is_ready {
            self.with_sq(clock, fx, |this, cx| {
                if let Some(a) = this.active.as_mut() {
                    let eff = a.link.set_auto_fetch(true, cx.clock.monotonic);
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
        if let Some(a) = self
            .active
            .as_mut()
            .filter(|a| a.radio_id == Some(radio_id))
        {
            a.awaiting_factory_reset = None;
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
                if self
                    .active
                    .as_ref()
                    .is_some_and(|a| a.radio_id == Some(radio_id))
                {
                    self.teardown_active_connection(true, false, fx)?;
                    self.store.clear_active_connection()?;
                }
                self.disconnect_all_sessions_for_radio(radio_id)?;
                for pk in self.store.complete_radio_erase(radio_id.0)? {
                    if let Ok(pk_bytes) = <[u8; 32]>::try_from(pk.as_slice()) {
                        self.delete_secret(PublicKey(pk_bytes));
                    }
                }
                self.watchlist_firmware_checked
                    .retain(|(rid, _), _| *rid != radio_id);
                self.swept_blocked_names.remove(&radio_id);
                self.pending_reactions.remove(&radio_id);
                self.pending_dm_reactions.remove(&radio_id);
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
                    pairing_id: row.pairing_id,
                })
            });
        }
        Ok(())
    }
}
