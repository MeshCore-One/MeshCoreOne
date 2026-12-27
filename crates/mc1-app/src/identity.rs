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

const MAX_SWITCHOVER_OFFLINE_QUEUE_DRAIN: u8 = 16;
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
        drained: u8,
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
        self.teardown_session_for_identity_import(preserve_node_config_import, cx)?;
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

    pub(crate) fn cancel_waiting_quiet_switchover(
        &mut self,
        had_node_config_import: bool,
        pump_sends: bool,
        cx: &mut Cx,
    ) -> AppRes<bool> {
        let was_waiting_quiet = self.active.as_mut().is_some_and(|a| {
            let is_waiting = matches!(
                &a.lifecycle,
                ConnectionLifecycle::Switchover(sw)
                    if matches!(sw.stage, IdentitySwitchoverStage::WaitingContactQuiet { .. })
            );
            if is_waiting {
                a.lifecycle = ConnectionLifecycle::Ready;
            }
            is_waiting
        });
        if !was_waiting_quiet {
            return Ok(false);
        }
        if !had_node_config_import {
            cx.fx.push(EngineEffect::Push(
                crate::types::PushEvent::IdentityImportFailed(
                    IdentityReceiptFailure::IdentityImportFailed,
                ),
            ));
        }
        if pump_sends {
            self.pump_unacked_sends(cx)?;
            self.try_start_next_channel_send(cx)?;
        }
        Ok(true)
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
            let extended_quiet = active
                .contact_quiet_until()
                .filter(|&until| until > clock.monotonic);
            let ConnectionLifecycle::Switchover(sw) = &mut active.lifecycle else {
                return None;
            };
            if let IdentitySwitchoverStage::WaitingContactQuiet { deadline, .. } = &mut sw.stage {
                if clock.monotonic < *deadline {
                    return None;
                }
                if let Some(until) = extended_quiet {
                    *deadline = until;
                    return None;
                }
            } else {
                return None;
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
        let preserve_node_config_import = self.is_node_config_import_running();
        if let Err(err) = self.with_sq(clock, fx, |this, cx| {
            this.teardown_session_for_identity_import(preserve_node_config_import, cx)?;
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::node_config_planner::{ConfigSections, NodeConfig};
    use crate::secret_store::RemoteOpId;
    use crate::types::{
        EngineInput, OpCompletion, PushEvent, SecretString, TransportDirective, WriteOutcome,
    };
    use mc1_codecs::{DeviceId, LinkGeneration, MonotonicMillis, UnixSeconds};
    use mc1_store::db::{SqliteStore, StoragePaths};
    use meshcore::{CommandCode, ErrorCode, ResponseCode};
    use std::sync::Arc;

    const TEST_PRV: [u8; 64] = [0x42; 64];

    fn clk(ms: u64, secs: u32) -> EngineClock {
        EngineClock {
            monotonic: MonotonicMillis(ms),
            unix: UnixSeconds(1_700_000_000 + secs),
        }
    }

    fn ok_frame() -> Vec<u8> {
        vec![ResponseCode::Ok.as_byte()]
    }

    fn self_info_frame(pk: [u8; 32], name: &str) -> Vec<u8> {
        let mut f = vec![ResponseCode::SelfInfo.as_byte(), 1, 20, 20];
        f.extend_from_slice(&pk);
        f.extend_from_slice(&0i32.to_le_bytes());
        f.extend_from_slice(&0i32.to_le_bytes());
        f.extend_from_slice(&[0, 0, 0, 0]);
        f.extend_from_slice(&915_000u32.to_le_bytes());
        f.extend_from_slice(&250_000u32.to_le_bytes());
        f.extend_from_slice(&[10, 5]);
        f.extend_from_slice(name.as_bytes());
        f
    }

    fn device_info_frame(fw: u8, max_contacts: u8, max_channels: u8, ver: &str) -> Vec<u8> {
        let mut f = vec![
            ResponseCode::DeviceInfo.as_byte(),
            fw,
            max_contacts / 2,
            max_channels,
        ];
        f.extend_from_slice(&0u32.to_le_bytes());
        let mut build = [0u8; 12];
        build[..4].copy_from_slice(b"2026");
        f.extend_from_slice(&build);
        let mut mfr = [0u8; 40];
        mfr[..6].copy_from_slice(b"Heltec");
        f.extend_from_slice(&mfr);
        let mut s = [0u8; 20];
        let vb = ver.as_bytes();
        s[..vb.len()].copy_from_slice(vb);
        f.extend_from_slice(&s);
        f
    }

    fn open_ready(
        pk: [u8; 32],
    ) -> (
        tempfile::TempDir,
        Arc<SqliteStore>,
        AppEngine,
        LinkGeneration,
    ) {
        use std::collections::VecDeque;

        let dir = tempfile::TempDir::new().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut engine = AppEngine::new(Arc::clone(&store));
        let mut t = 100u64;
        let mut pending: VecDeque<(LinkGeneration, Vec<u8>)> = VecDeque::new();
        let push_and_ack = |e: &mut AppEngine,
                            fx: Vec<EngineEffect>,
                            q: &mut VecDeque<(LinkGeneration, Vec<u8>)>,
                            t: &mut u64| {
            for eff in fx {
                if let EngineEffect::Transport(TransportDirective::SendFrame {
                    generation,
                    write_id,
                    bytes,
                }) = eff
                {
                    *t += 1;
                    let _ = e.step(
                        EngineInput::WriteCompleted {
                            generation,
                            write_id,
                            outcome: WriteOutcome::Acked,
                        },
                        clk(*t, 0),
                    );
                    q.push_back((generation, bytes.to_vec()));
                }
            }
        };

        let fx0 = engine
            .step(
                EngineInput::TransportConnected {
                    transport_id: DeviceId([0x11; 16]),
                    connection_method: Some(
                        mc1_store::backup::dto::ConnectionMethodDto::Bluetooth {
                            display_name: Some("Radio".into()),
                            peripheral_uuid: [0x11; 16],
                        },
                    ),
                    utc_offset_secs: None,
                    force_full_sync: false,
                },
                clk(t, 0),
            )
            .unwrap();
        let g = engine.active().unwrap().generation;
        push_and_ack(&mut engine, fx0, &mut pending, &mut t);

        while !matches!(
            engine.active().unwrap().lifecycle,
            ConnectionLifecycle::Ready
        ) {
            let (generation, cmd) = pending.pop_front().expect("handshake/sync command pending");
            let reply_frames: Vec<Vec<u8>> = match CommandCode::from_byte(cmd[0]) {
                Some(CommandCode::DeviceQuery) => vec![device_info_frame(14, 100, 1, "v1.19.0")],
                Some(CommandCode::AppStart) => vec![self_info_frame(pk, "Radio")],
                Some(CommandCode::GetTime) => {
                    let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                    f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                    vec![f]
                }
                Some(
                    CommandCode::SetTime | CommandCode::SetCustomVar | CommandCode::SetFloodScope,
                ) => vec![ok_frame()],
                Some(CommandCode::GetAutoAddConfig) => {
                    vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
                }
                Some(CommandCode::GetDefaultFloodScope) => {
                    vec![vec![ResponseCode::DefaultFloodScope.as_byte()]]
                }
                Some(CommandCode::ExportPrivateKey) => vec![vec![ResponseCode::Disabled.as_byte()]],
                Some(CommandCode::GetContacts) => vec![
                    vec![ResponseCode::ContactStart.as_byte(), 0, 0, 0, 0],
                    vec![ResponseCode::ContactEnd.as_byte(), 0, 0, 0, 0],
                ],
                Some(CommandCode::GetChannel) => {
                    let mut ch = vec![ResponseCode::ChannelInfo.as_byte(), cmd[1]];
                    ch.extend_from_slice(&[0u8; 32]);
                    ch.extend_from_slice(&[0u8; 16]);
                    vec![ch]
                }
                Some(CommandCode::GetMessage) => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                other => panic!("unexpected setup command: {other:?}"),
            };
            for frame in reply_frames {
                t += 5;
                let fx = engine
                    .step(
                        EngineInput::InboundFrame {
                            generation,
                            bytes: frame,
                        },
                        clk(t, 0),
                    )
                    .unwrap();
                push_and_ack(&mut engine, fx, &mut pending, &mut t);
            }
        }
        (dir, store, engine, g)
    }

    #[test]
    fn enqueue_failure_rolls_back_inline_and_deferred_switchover_without_double_emit() {
        let key_hex: String = TEST_PRV.iter().map(|b| format!("{b:02x}")).collect();

        let (_dir1, store1, mut engine1, _g1) = open_ready([0x21; 32]);
        engine1
            .active
            .as_mut()
            .unwrap()
            .link
            .on_transport_disconnected();
        let err = engine1
            .step(
                EngineInput::ImportNodeConfig {
                    op_id: RemoteOpId(91),
                    config: Box::new(NodeConfig {
                        private_key: Some(SecretString::new(key_hex.clone())),
                        ..Default::default()
                    }),
                    sections: ConfigSections {
                        node_identity: true,
                        ..Default::default()
                    },
                },
                clk(1_000, 1),
            )
            .unwrap_err();
        assert_eq!(
            err.effects
                .iter()
                .filter(|e| matches!(
                    e,
                    EngineEffect::Op(OpCompletion::NodeConfigImported {
                        op_id: RemoteOpId(91),
                        ..
                    })
                ))
                .count(),
            1
        );
        assert!(err.effects.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::IdentityImportFailed(
                IdentityReceiptFailure::IdentityImportFailed
            ))
        )));
        assert!(engine1.active.is_none());
        assert_eq!(store1.pending_identity_import().unwrap(), None);

        let (_dir2, store2, mut engine2, _g2) = open_ready([0x22; 32]);
        engine2
            .active
            .as_mut()
            .unwrap()
            .note_contact_write(MonotonicMillis(10_000));
        let fx_start = engine2
            .step(
                EngineInput::ImportNodeConfig {
                    op_id: RemoteOpId(92),
                    config: Box::new(NodeConfig {
                        private_key: Some(SecretString::new(key_hex)),
                        ..Default::default()
                    }),
                    sections: ConfigSections {
                        node_identity: true,
                        ..Default::default()
                    },
                },
                clk(11_000, 11),
            )
            .unwrap();
        assert!(fx_start.is_empty());
        assert_eq!(store2.pending_identity_import().unwrap(), None);

        engine2
            .active
            .as_mut()
            .unwrap()
            .link
            .on_transport_disconnected();
        let fx_tick = engine2.step(EngineInput::Tick, clk(15_500, 15)).unwrap();
        assert_eq!(
            fx_tick
                .iter()
                .filter(|e| matches!(
                    e,
                    EngineEffect::Op(OpCompletion::NodeConfigImported {
                        op_id: RemoteOpId(92),
                        result: Err(OpError::IdentityImportFailed(
                            IdentityReceiptFailure::IdentityImportFailed
                        )),
                    })
                ))
                .count(),
            1
        );
        assert!(fx_tick.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::IdentityImportFailed(
                IdentityReceiptFailure::IdentityImportFailed
            ))
        )));
        assert!(engine2.active.is_none());
        assert_eq!(store2.pending_identity_import().unwrap(), None);
    }

    #[test]
    fn sqlite_fault_during_pending_import_write_or_clear_tears_down_without_wedging() {
        let key_hex: String = TEST_PRV.iter().map(|b| format!("{b:02x}")).collect();

        let (_dir1, store1, mut engine1, _g1) = open_ready([0x23; 32]);
        store1
            .with_write_tx(|tx| {
                tx.execute(
                    "CREATE TRIGGER fail_pending_insert BEFORE INSERT ON store_meta \
                     WHEN NEW.key = 'pending_identity_import' \
                     BEGIN SELECT RAISE(ABORT, 'injected insert fault'); END;",
                    (),
                )?;
                Ok(())
            })
            .unwrap();
        let err = engine1
            .step(
                EngineInput::ImportNodeConfig {
                    op_id: RemoteOpId(93),
                    config: Box::new(NodeConfig {
                        private_key: Some(SecretString::new(key_hex.clone())),
                        ..Default::default()
                    }),
                    sections: ConfigSections {
                        node_identity: true,
                        ..Default::default()
                    },
                },
                clk(1_000, 1),
            )
            .unwrap_err();
        assert!(matches!(err.error, AppEngineError::Storage(_)));
        assert_eq!(
            err.effects
                .iter()
                .filter(|e| matches!(
                    e,
                    EngineEffect::Op(OpCompletion::NodeConfigImported {
                        op_id: RemoteOpId(93),
                        ..
                    })
                ))
                .count(),
            1
        );
        assert!(err.effects.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::IdentityImportFailed(
                IdentityReceiptFailure::IdentityImportFailed
            ))
        )));
        assert!(engine1.active.is_none());

        let (_dir2, store2, mut engine2, g2) = open_ready([0x24; 32]);
        let fx_sw = engine2
            .step(
                EngineInput::ImportNodeConfig {
                    op_id: RemoteOpId(94),
                    config: Box::new(NodeConfig {
                        private_key: Some(SecretString::new(key_hex)),
                        ..Default::default()
                    }),
                    sections: ConfigSections {
                        node_identity: true,
                        ..Default::default()
                    },
                },
                clk(1_000, 1),
            )
            .unwrap();
        for eff in &fx_sw {
            if let EngineEffect::Transport(TransportDirective::SendFrame {
                generation,
                write_id,
                bytes,
            }) = eff
            {
                assert_eq!(bytes[0], CommandCode::ImportPrivateKey.as_byte());
                let _ = engine2.step(
                    EngineInput::WriteCompleted {
                        generation: *generation,
                        write_id: *write_id,
                        outcome: WriteOutcome::Acked,
                    },
                    clk(1_005, 1),
                );
            }
        }
        store2
            .with_write_tx(|tx| {
                tx.execute(
                    "CREATE TRIGGER fail_pending_delete BEFORE DELETE ON store_meta \
                     WHEN OLD.key = 'pending_identity_import' \
                     BEGIN SELECT RAISE(ABORT, 'injected delete fault'); END;",
                    (),
                )?;
                Ok(())
            })
            .unwrap();
        let err_code = ErrorCode::IllegalArgument.as_byte();
        let fx_rej = engine2
            .step(
                EngineInput::InboundFrame {
                    generation: g2,
                    bytes: vec![ResponseCode::Error.as_byte(), err_code],
                },
                clk(1_010, 1),
            )
            .unwrap();
        assert_eq!(
            fx_rej
                .iter()
                .filter(|e| matches!(
                    e,
                    EngineEffect::Op(OpCompletion::NodeConfigImported {
                        op_id: RemoteOpId(94),
                        result: Err(OpError::IdentityImportFailed(
                            IdentityReceiptFailure::DeviceError { code }
                        )),
                    }) if *code == err_code
                ))
                .count(),
            1
        );
        assert!(fx_rej.iter().any(|e| matches!(
            e,
            EngineEffect::Push(PushEvent::IdentityImportFailed(
                IdentityReceiptFailure::DeviceError { code }
            )) if *code == err_code
        )));
        assert!(engine2.active.is_none());
    }
}
