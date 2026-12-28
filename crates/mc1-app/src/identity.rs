use crate::engine::{AppEngine, ConnectionLifecycle};
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::node_config::ActiveNodeConfigOp;
use crate::radio_link::CommandOutput;
use crate::types::{EngineClock, EngineEffect, IdentityReceiptFailure, PrivateKeyBytes};
use curve25519_dalek::edwards::EdwardsPoint;
use mc1_codecs::{DeviceId, MonotonicMillis, PublicKey, RadioId};
use mc1_store::mc1_log;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{Command, InboundPacket, SelfInfo};
use tracing::Level;
use zeroize::Zeroizing;

const MAX_SWITCHOVER_OFFLINE_QUEUE_DRAIN: u16 = 512;
pub(crate) const CONTACT_WRITE_QUIET_WINDOW_MS: u64 = 5_500;

fn derive_public_key_from_private_key(private_key: &[u8; 64]) -> PublicKey {
    let mut scalar = Zeroizing::new([0u8; 32]);
    scalar.copy_from_slice(&private_key[..32]);
    PublicKey(
        EdwardsPoint::mul_base_clamped(*scalar)
            .compress()
            .to_bytes(),
    )
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum IdentitySwitchoverStage {
    WaitingContactQuiet {
        private_key: Box<PrivateKeyBytes>,
        deadline: MonotonicMillis,
    },
    Importing,
    DrainingOfflineQueue {
        drained: u16,
    },
}

pub(crate) struct IdentitySwitchoverState {
    pub(crate) source_device_id: DeviceId,
    pub(crate) source_radio_id: RadioId,
    pub(crate) source_public_key: PublicKey,
    pub(crate) target_public_key: PublicKey,
    pub(crate) stage: IdentitySwitchoverStage,
    pub(crate) new_info: Option<SelfInfo>,
}

impl IdentitySwitchoverState {
    pub(crate) fn next_deadline(&self) -> Option<MonotonicMillis> {
        match self.stage {
            IdentitySwitchoverStage::WaitingContactQuiet { deadline, .. } => Some(deadline),
            IdentitySwitchoverStage::Importing
            | IdentitySwitchoverStage::DrainingOfflineQueue { .. } => None,
        }
    }
}

impl AppEngine {
    pub(crate) fn handle_import_identity_key(
        &mut self,
        private_key: PrivateKeyBytes,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        if self.is_node_config_import_running() {
            return Err(AppEngineError::InvalidState(
                "node config import already owns identity switchover",
            ));
        }
        self.with_sq(clock, fx, |this, cx| {
            this.begin_identity_switchover_into(private_key, false, cx)
        })
    }

    pub(crate) fn begin_identity_switchover_into(
        &mut self,
        private_key: PrivateKeyBytes,
        preserve_node_config_import: bool,
        cx: &mut Cx,
    ) -> AppRes {
        let id_err = OpError::IdentityImportFailed(IdentityReceiptFailure::IdentityImportFailed);
        let ready = self.active.as_ref().map(|a| {
            (
                matches!(a.lifecycle, ConnectionLifecycle::Ready),
                a.device_id,
                a.radio_id,
                a.public_key,
            )
        });
        let (dev_id, rid, pk) = match ready {
            None => {
                if preserve_node_config_import {
                    self.abort_node_config_ops(OpError::NotConnected, cx.fx);
                }
                return Err(AppEngineError::NotConnected);
            }
            Some((false, ..)) => {
                if preserve_node_config_import {
                    self.abort_node_config_ops(id_err, cx.fx);
                }
                return Err(AppEngineError::InvalidState(
                    "connection is not ready for identity import",
                ));
            }
            Some((true, Some(d), Some(r), Some(p))) => (d, r, p),
            Some(_) => {
                if preserve_node_config_import {
                    self.abort_node_config_ops(id_err, cx.fx);
                }
                return Err(AppEngineError::InvalidState(
                    "connection identity not yet resolved",
                ));
            }
        };
        let target_public_key = derive_public_key_from_private_key(&private_key.0);
        self.store
            .validate_identity_import_target(dev_id.0, rid.0, pk.0, target_public_key.0)?;
        let quiet_until = self
            .active
            .as_ref()
            .and_then(|a| a.contact_quiet_until())
            .filter(|&until| until > cx.clock.monotonic);
        self.teardown_session_for_identity_import(preserve_node_config_import, cx)?;
        if let Some(deadline) = quiet_until {
            if let Some(active) = self.active.as_mut() {
                active.lifecycle =
                    ConnectionLifecycle::Switchover(Box::new(IdentitySwitchoverState {
                        source_device_id: dev_id,
                        source_radio_id: rid,
                        source_public_key: pk,
                        target_public_key,
                        stage: IdentitySwitchoverStage::WaitingContactQuiet {
                            private_key: Box::new(private_key),
                            deadline,
                        },
                        new_info: None,
                    }));
            }
            return Ok(());
        }
        if let Some(active) = self.active.as_mut() {
            active.lifecycle = ConnectionLifecycle::Switchover(Box::new(IdentitySwitchoverState {
                source_device_id: dev_id,
                source_radio_id: rid,
                source_public_key: pk,
                target_public_key,
                stage: IdentitySwitchoverStage::Importing,
                new_info: None,
            }));
        }
        self.start_identity_key_import(rid, target_public_key, &private_key, cx)
    }

    fn teardown_session_for_identity_import(
        &mut self,
        preserve_node_config_import: bool,
        cx: &mut Cx,
    ) -> AppRes {
        self.abort_all_remote_ops_for_switchover_or_erase(OpError::Cancelled, cx)?;
        self.abort_settings_for_switchover_or_erase(preserve_node_config_import, false, cx)?;
        self.end_sync_activity_once(cx.fx);
        if let Some(active) = self.active.as_mut() {
            let sync_cancels = active
                .link
                .cancel_matching(CommandTag::is_sync_command, cx.clock.monotonic);
            cx.sq.extend(sync_cancels);
            let _ = active.link.set_auto_fetch(false, cx.clock.monotonic);
            active.send_queue.clear_for_hydration();
            active.sync = crate::sync::SyncState::default();
            active.live_discovery = crate::live_discovery::LiveDiscoveryState::default();
        }
        Ok(())
    }

    fn start_identity_key_import(
        &mut self,
        rid: RadioId,
        target_public_key: PublicKey,
        private_key: &PrivateKeyBytes,
        cx: &mut Cx,
    ) -> AppRes {
        if let Err(err) = self
            .store
            .set_pending_identity_import(rid.0, target_public_key.0)
        {
            let _ = self.fail_identity_switchover(
                IdentityReceiptFailure::IdentityImportFailed,
                false,
                cx.fx,
            );
            return Err(AppEngineError::Storage(err));
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::Identity {
                for_reconnection: false,
            },
            Command::ImportPrivateKey(meshcore::Secret::new(private_key.0)),
            cx.clock,
            cx.sq,
        ) {
            let _ = self.fail_identity_switchover(
                IdentityReceiptFailure::IdentityImportFailed,
                true,
                cx.fx,
            );
            return Err(err);
        }
        Ok(())
    }

    pub(crate) fn fire_due_identity_switchover_timers(
        &mut self,
        clock: EngineClock,
        fx: &mut Fx,
    ) -> AppRes {
        let ready = self.active.as_mut().and_then(|active| {
            if active.erase_in_progress {
                return None;
            }
            let ConnectionLifecycle::Switchover(sw) = &mut active.lifecycle else {
                return None;
            };
            match &sw.stage {
                IdentitySwitchoverStage::WaitingContactQuiet { deadline, .. }
                    if clock.monotonic >= *deadline => {}
                _ => return None,
            }
            let prev = std::mem::replace(&mut sw.stage, IdentitySwitchoverStage::Importing);
            match prev {
                IdentitySwitchoverStage::WaitingContactQuiet { private_key, .. } => {
                    Some((sw.source_radio_id, sw.target_public_key, private_key))
                }
                _ => None,
            }
        });
        let Some((rid, target_public_key, private_key)) = ready else {
            return Ok(());
        };
        if let Err(err) = self.with_sq(clock, fx, |this, cx| {
            this.start_identity_key_import(rid, target_public_key, &private_key, cx)
        }) {
            mc1_log!(
                Level::WARN,
                "deferred identity switchover start failed",
                pub error = %err
            );
        }
        Ok(())
    }

    pub(crate) fn on_identity_prepare_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        if let Err(err) = out {
            let (failure, clear_pending) = match err {
                SessionError::DeviceError { code } => {
                    (IdentityReceiptFailure::DeviceError { code }, true)
                }
                SessionError::FeatureDisabled => (IdentityReceiptFailure::FeatureDisabled, true),
                _ => (IdentityReceiptFailure::IdentityImportFailed, false),
            };
            mc1_log!(Level::WARN, "identity private key import rejected", pub error = %err);
            return self.fail_identity_switchover(failure, clear_pending, cx.fx);
        }
        if let Err(err) = self.enqueue_command_into(
            CommandTag::Identity {
                for_reconnection: true,
            },
            Command::Start { client_id: None },
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(
                Level::WARN,
                "failed to enqueue Start after identity private key import",
                pub error = %err
            );
            return self.fail_identity_switchover(
                IdentityReceiptFailure::IdentityImportFailed,
                false,
                cx.fx,
            );
        }
        Ok(())
    }

    pub(crate) fn on_identity_import_finished(&mut self, out: CmdOut, cx: &mut Cx) -> AppRes {
        let Ok(CommandOutput::Packet(InboundPacket::SelfInfo(new_info))) = out else {
            return self.fail_identity_switchover(
                IdentityReceiptFailure::IdentityImportFailed,
                false,
                cx.fx,
            );
        };
        let drain_needed = {
            let Some(ConnectionLifecycle::Switchover(sw)) =
                self.active.as_mut().map(|a| &mut a.lifecycle)
            else {
                return Ok(());
            };
            if new_info.public_key != sw.target_public_key.0 {
                return self.fail_identity_switchover(
                    IdentityReceiptFailure::IdentityImportFailed,
                    true,
                    cx.fx,
                );
            }
            let changed = new_info.public_key != sw.source_public_key.0;
            sw.new_info = Some(new_info);
            if changed {
                sw.stage = IdentitySwitchoverStage::DrainingOfflineQueue { drained: 0 };
            }
            changed
        };
        if drain_needed {
            if let Err(err) = self.enqueue_command_into(
                CommandTag::IdentityDrainOfflineQueue,
                Command::GetMessage,
                cx.clock,
                cx.sq,
            ) {
                mc1_log!(
                    Level::WARN,
                    "failed to enqueue offline queue drain during identity switchover",
                    pub error = %err
                );
                return self.fail_identity_switchover(
                    IdentityReceiptFailure::IdentityImportFailed,
                    false,
                    cx.fx,
                );
            }
            return Ok(());
        }
        self.run_switchover_commit(cx)
    }

    pub(crate) fn on_identity_drain_offline_queue_finished(
        &mut self,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(drained) = self.active.as_ref().and_then(|a| match &a.lifecycle {
            ConnectionLifecycle::Switchover(sw) => match sw.stage {
                IdentitySwitchoverStage::DrainingOfflineQueue { drained } => Some(drained),
                _ => None,
            },
            _ => None,
        }) else {
            return Ok(());
        };
        match out {
            Ok(CommandOutput::Packet(InboundPacket::NoMoreMessages)) => {
                self.run_switchover_commit(cx)
            }
            Ok(CommandOutput::Packet(
                InboundPacket::ContactMessageReceived(_)
                | InboundPacket::ChannelMessageReceived(_)
                | InboundPacket::ChannelDataReceived(_),
            )) => {
                let next_drained = drained.saturating_add(1);
                if next_drained >= MAX_SWITCHOVER_OFFLINE_QUEUE_DRAIN {
                    mc1_log!(
                        Level::WARN,
                        "switchover offline queue drain reached frame cap"
                    );
                    return self.run_switchover_commit(cx);
                }
                if let Some(ConnectionLifecycle::Switchover(sw)) =
                    self.active.as_mut().map(|a| &mut a.lifecycle)
                {
                    sw.stage = IdentitySwitchoverStage::DrainingOfflineQueue {
                        drained: next_drained,
                    };
                }
                if let Err(err) = self.enqueue_command_into(
                    CommandTag::IdentityDrainOfflineQueue,
                    Command::GetMessage,
                    cx.clock,
                    cx.sq,
                ) {
                    mc1_log!(
                        Level::WARN,
                        "failed to enqueue next offline queue drain during identity switchover",
                        pub error = %err
                    );
                    return self.fail_identity_switchover(
                        IdentityReceiptFailure::IdentityImportFailed,
                        false,
                        cx.fx,
                    );
                }
                Ok(())
            }
            Ok(_) | Err(_) => self.fail_identity_switchover(
                IdentityReceiptFailure::IdentityImportFailed,
                false,
                cx.fx,
            ),
        }
    }

    fn run_switchover_commit(&mut self, cx: &mut Cx) -> AppRes {
        let result = self.commit_identity_switchover(cx);
        if let Err(ref err) = result {
            let _ = self.store.clear_pending_identity_import();
            self.abort_node_config_ops(OpError::StorageError(err.to_string()), cx.fx);
            let _ = self.teardown_active_connection(true, false, cx.fx);
        }
        result
    }

    fn commit_identity_switchover(&mut self, cx: &mut Cx) -> AppRes {
        let Some((source_device_id, source_radio_id, source_public_key, method, new_info)) = self
            .active
            .as_ref()
            .and_then(|active| match &active.lifecycle {
                ConnectionLifecycle::Switchover(sw) => Some((
                    sw.source_device_id,
                    sw.source_radio_id,
                    sw.source_public_key,
                    active.connection_method.clone(),
                    sw.new_info.clone()?,
                )),
                _ => None,
            })
        else {
            return Ok(());
        };
        let updated = self.store.import_connection_identity(
            source_device_id.0,
            source_radio_id.0,
            source_public_key.0,
            &new_info,
            method,
            Some(f64::from(cx.clock.unix.0)),
        )?;
        let Some(selected) = updated else {
            return self.fail_identity_switchover(IdentityReceiptFailure::StaleSource, true, cx.fx);
        };
        self.cleanup_rotated_identity_side_effects(
            source_radio_id,
            RadioId(selected.radio_id),
            source_public_key,
            PublicKey(new_info.public_key),
        )?;
        let (device_id, radio_id, public_key) = (
            DeviceId(selected.id),
            RadioId(selected.radio_id),
            PublicKey(new_info.public_key),
        );
        let erase_in_progress = self.store.is_radio_erase_pending(radio_id.0)?;
        let has_preserved_import = self.active.as_mut().is_some_and(|active| {
            let preserved_node_config = std::mem::take(&mut active.settings.node_config);
            let has_import = matches!(
                preserved_node_config.active,
                Some(ActiveNodeConfigOp::Import(_))
            );
            active.radio_private_key = None;
            active.private_key_export_unsupported = false;
            active.active_trace_tags.clear();
            active.link.reset_for_switchover(new_info);
            active.device_id = Some(device_id);
            active.radio_id = Some(radio_id);
            active.public_key = Some(public_key);
            active.erase_in_progress = erase_in_progress;
            active.sync = crate::sync::SyncState::default();
            active.live_discovery = crate::live_discovery::LiveDiscoveryState::default();
            active.send_queue.clear_for_hydration();
            active.rx_log = crate::rx_log::RxLogState::default();
            active.rooms = crate::room_server::RoomServerState::default();
            active.watchlist = crate::watchlist::WatchlistRunState::default();
            active.settings = crate::settings::SettingsOpsState {
                node_config: preserved_node_config,
                ..Default::default()
            };
            active.lifecycle = if has_import {
                ConnectionLifecycle::PostSwitchoverImport
            } else {
                ConnectionLifecycle::Syncing
            };
            has_import
        });
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::IdentityImportSucceeded {
                device_id,
                radio_id,
                public_key,
            },
        ));
        if has_preserved_import {
            return self.on_config_import_identity_switchover_committed(radio_id, cx);
        }
        self.start_established_session(radio_id, cx)
    }

    pub(crate) fn cleanup_rotated_identity_side_effects(
        &mut self,
        source_radio_id: RadioId,
        adopted_radio_id: RadioId,
        source_public_key: PublicKey,
        new_public_key: PublicKey,
    ) -> AppRes {
        self.disconnect_all_sessions_for_radio(source_radio_id)?;
        if adopted_radio_id != source_radio_id {
            self.disconnect_all_sessions_for_radio(adopted_radio_id)?;
        }
        if new_public_key != source_public_key {
            self.drop_stale_vcontact(source_radio_id, source_public_key)?;
            if adopted_radio_id != source_radio_id {
                self.drop_stale_vcontact(adopted_radio_id, source_public_key)?;
            }
        }
        Ok(())
    }

    fn drop_stale_vcontact(&self, radio_id: RadioId, old_public_key: PublicKey) -> AppRes {
        if let Some(vkey) = zc_vcontact_public_key(&old_public_key.0)
            && let Some(stale) = self
                .store
                .fetch_contact_without_avatar_by_public_key(radio_id.0, &vkey)?
        {
            self.store.delete_contact(stale.id)?;
        }
        Ok(())
    }

    pub(crate) fn fail_identity_switchover(
        &mut self,
        failure: IdentityReceiptFailure,
        clear_pending: bool,
        fx: &mut Fx,
    ) -> AppRes {
        if clear_pending && let Err(err) = self.store.clear_pending_identity_import() {
            mc1_log!(
                Level::WARN,
                "failed to clear pending identity import during switchover failure",
                pub error = %err
            );
        }
        self.abort_node_config_ops(OpError::IdentityImportFailed(failure), fx);
        fx.push(EngineEffect::Push(
            crate::types::PushEvent::IdentityImportFailed(failure),
        ));
        self.teardown_active_connection(true, false, fx)
    }
}
