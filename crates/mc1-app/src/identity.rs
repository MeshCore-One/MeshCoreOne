use crate::engine::{ActiveConnection, AppEngine, SessionLifecycle};
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, OpError};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::CommandOutput;
use crate::sync_inbound::DeliveryContext;
use crate::types::{EngineClock, EngineEffect, IdentityReceiptFailure, PrivateKeyBytes};
use curve25519_dalek::edwards::EdwardsPoint;
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::mc1_log;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{Command, InboundPacket, SelfInfo};
use tracing::Level;
use zeroize::Zeroizing;

const COMPANION_OFFLINE_QUEUE_CAPACITY: u16 = 16;
const PRE_IMPORT_QUEUE_FLUSH_CAP: u16 = COMPANION_OFFLINE_QUEUE_CAPACITY * 2;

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
    FlushingSourceRadioQueueBeforeImport {
        private_key: Box<PrivateKeyBytes>,
        flushed: u16,
    },
    Importing,
}

pub(crate) struct IdentitySwitchoverState {
    pub(crate) source_radio_id: RadioId,
    pub(crate) source_public_key: PublicKey,
    pub(crate) target_public_key: PublicKey,
    pub(crate) stage: IdentitySwitchoverStage,
    pub(crate) new_info: Option<SelfInfo>,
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
        let (rid, pk) = match self.active.as_ref() {
            None => {
                if preserve_node_config_import {
                    self.abort_node_config_ops(OpError::NotConnected, cx.fx);
                }
                return Err(AppEngineError::NotConnected);
            }
            Some(ActiveConnection::Handshaking(_)) => {
                if preserve_node_config_import {
                    self.abort_node_config_ops(id_err, cx.fx);
                }
                return Err(AppEngineError::InvalidState(
                    "connection is not ready for identity import",
                ));
            }
            Some(ActiveConnection::Established(s)) if !s.is_ready() => {
                if preserve_node_config_import {
                    self.abort_node_config_ops(id_err, cx.fx);
                }
                return Err(AppEngineError::InvalidState(
                    "connection is not ready for identity import",
                ));
            }
            Some(ActiveConnection::Established(s)) => (s.radio_id, s.public_key),
        };
        let target_public_key = derive_public_key_from_private_key(&private_key.0);
        self.store
            .validate_identity_import_target(rid.0, pk.0, target_public_key.0)?;
        self.teardown_session_for_identity_import(preserve_node_config_import, cx)?;
        if target_public_key != pk {
            if let Some(session) = self.session_mut() {
                session.lifecycle =
                    SessionLifecycle::Switchover(Box::new(IdentitySwitchoverState {
                        source_radio_id: rid,
                        source_public_key: pk,
                        target_public_key,
                        stage: IdentitySwitchoverStage::FlushingSourceRadioQueueBeforeImport {
                            private_key: Box::new(private_key),
                            flushed: 0,
                        },
                        new_info: None,
                    }));
            }
            return self.flush_pre_import_queue_to_source_radio(cx);
        }
        if let Some(session) = self.session_mut() {
            session.lifecycle = SessionLifecycle::Switchover(Box::new(IdentitySwitchoverState {
                source_radio_id: rid,
                source_public_key: pk,
                target_public_key,
                stage: IdentitySwitchoverStage::Importing,
                new_info: None,
            }));
        }
        self.start_identity_key_import(rid, target_public_key, &private_key, cx)
    }

    fn flush_pre_import_queue_to_source_radio(&mut self, cx: &mut Cx) -> AppRes {
        if let Err(err) = self.enqueue_command_into(
            CommandTag::IdentityFlushPreImportQueue,
            Command::GetMessage,
            cx.clock,
            cx.sq,
        ) {
            mc1_log!(
                Level::WARN,
                "failed to enqueue pre-import offline queue flush during identity switchover",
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

    fn begin_importing_after_pre_import_flush(&mut self, cx: &mut Cx) -> AppRes {
        let ready = self.session_mut().and_then(|session| {
            let SessionLifecycle::Switchover(sw) = &mut session.lifecycle else {
                return None;
            };
            let prev = std::mem::replace(&mut sw.stage, IdentitySwitchoverStage::Importing);
            match prev {
                IdentitySwitchoverStage::FlushingSourceRadioQueueBeforeImport {
                    private_key,
                    ..
                } => Some((sw.source_radio_id, sw.target_public_key, private_key)),
                other => {
                    sw.stage = other;
                    None
                }
            }
        });
        let Some((rid, target_public_key, private_key)) = ready else {
            return Ok(());
        };
        self.start_identity_key_import(rid, target_public_key, &private_key, cx)
    }

    pub(crate) fn on_identity_pre_import_flush_finished(
        &mut self,
        out: CmdOut,
        cx: &mut Cx,
    ) -> AppRes {
        let Some(flushed) = self.session().and_then(|s| match &s.lifecycle {
            SessionLifecycle::Switchover(sw) => match sw.stage {
                IdentitySwitchoverStage::FlushingSourceRadioQueueBeforeImport {
                    flushed, ..
                } => Some(flushed),
                IdentitySwitchoverStage::Importing => None,
            },
            _ => None,
        }) else {
            return Ok(());
        };
        match out {
            Ok(CommandOutput::Packet(InboundPacket::NoMoreMessages)) => {
                self.begin_importing_after_pre_import_flush(cx)
            }
            Ok(CommandOutput::Packet(pkt @ InboundPacket::ContactMessageReceived(_)))
            | Ok(CommandOutput::Packet(pkt @ InboundPacket::ChannelMessageReceived(_)))
            | Ok(CommandOutput::Packet(pkt @ InboundPacket::ChannelDataReceived(_))) => {
                if !self.session().is_some_and(|s| s.erase_in_progress) {
                    match pkt {
                        InboundPacket::ContactMessageReceived(msg) => {
                            self.handle_inbound_contact_message(msg, DeliveryContext::Live, cx)?;
                        }
                        InboundPacket::ChannelMessageReceived(msg) => {
                            self.handle_inbound_channel_message(
                                msg,
                                DeliveryContext::Live,
                                cx.clock,
                                cx.fx,
                            )?;
                        }
                        InboundPacket::ChannelDataReceived(d) => {
                            self.handle_inbound_channel_datagram(
                                d,
                                DeliveryContext::Live,
                                cx.clock,
                                cx.fx,
                            )?;
                        }
                        _ => {}
                    }
                }
                let next_flushed = flushed.saturating_add(1);
                if next_flushed >= PRE_IMPORT_QUEUE_FLUSH_CAP {
                    mc1_log!(
                        Level::WARN,
                        "pre-import offline queue flush reached frame cap"
                    );
                    return self.begin_importing_after_pre_import_flush(cx);
                }
                if let Some(SessionLifecycle::Switchover(sw)) =
                    self.session_mut().map(|s| &mut s.lifecycle)
                    && let IdentitySwitchoverStage::FlushingSourceRadioQueueBeforeImport {
                        flushed: ref mut count,
                        ..
                    } = sw.stage
                {
                    *count = next_flushed;
                }
                self.flush_pre_import_queue_to_source_radio(cx)
            }
            Ok(_) | Err(_) => self.fail_identity_switchover(
                IdentityReceiptFailure::IdentityImportFailed,
                false,
                cx.fx,
            ),
        }
    }

    fn teardown_session_for_identity_import(
        &mut self,
        preserve_node_config_import: bool,
        cx: &mut Cx,
    ) -> AppRes {
        self.abort_all_remote_ops_for_switchover_or_erase(OpError::Cancelled, cx)?;
        self.abort_settings_for_switchover_or_erase(preserve_node_config_import, false, cx)?;
        self.end_sync_activity_once(cx.fx);
        if let Some(session) = self.session_mut() {
            let sync_cancels = session
                .link
                .cancel_matching(CommandTag::is_sync_command, cx.clock);
            cx.sq.extend(sync_cancels);
            let _ = session.link.set_auto_fetch(false, cx.clock.monotonic);
            session.send_queue.clear_for_hydration();
            session.sync = crate::sync::SyncState::default();
            session.live_discovery = crate::live_discovery::LiveDiscoveryState::default();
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
        {
            let Some(SessionLifecycle::Switchover(sw)) =
                self.session_mut().map(|s| &mut s.lifecycle)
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
            sw.new_info = Some(new_info);
        }
        self.run_switchover_commit(cx)
    }

    fn run_switchover_commit(&mut self, cx: &mut Cx) -> AppRes {
        let result = self.commit_identity_switchover(cx);
        if let Err(ref err) = result {
            let _ = self.store.clear_pending_identity_import();
            self.abort_node_config_ops(OpError::StorageError(err.to_string()), cx.fx);
            let _ = self.teardown_active_connection(true, false, None, cx.fx);
        }
        result
    }

    fn commit_identity_switchover(&mut self, cx: &mut Cx) -> AppRes {
        let Some((source_radio_id, source_public_key, endpoint, new_info)) =
            self.session().and_then(|session| match &session.lifecycle {
                SessionLifecycle::Switchover(sw) => Some((
                    sw.source_radio_id,
                    sw.source_public_key,
                    session.endpoint.clone(),
                    sw.new_info.clone()?,
                )),
                _ => None,
            })
        else {
            return Ok(());
        };
        let updated = self.store.import_connection_identity(
            source_radio_id.0,
            source_public_key.0,
            &new_info,
            endpoint,
            Some(unix_secs_to_ms(cx.clock.unix.0)),
        )?;
        let Some(outcome) = updated else {
            return self.fail_identity_switchover(IdentityReceiptFailure::StaleSource, true, cx.fx);
        };
        self.delete_orphaned_secrets(&outcome.orphaned_secrets);
        let selected = outcome.device;
        self.cleanup_rotated_identity_side_effects(
            source_radio_id,
            RadioId(selected.radio_id),
            source_public_key,
            PublicKey(new_info.public_key),
        )?;
        let (radio_id, public_key) = (RadioId(selected.radio_id), PublicKey(new_info.public_key));
        let erase_in_progress = self.store.is_radio_erase_pending(radio_id.0)?;
        let Some(ActiveConnection::Established(old_session)) = self.active.take() else {
            return Ok(());
        };
        let (new_session, has_preserved_import) = old_session.replace_for_identity_switchover(
            radio_id,
            public_key,
            new_info,
            erase_in_progress,
        );
        self.active = Some(ActiveConnection::Established(Box::new(new_session)));
        cx.fx.push(EngineEffect::Push(
            crate::types::PushEvent::IdentityImportSucceeded {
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
        self.disconnect_all_sessions_for_radio(source_radio_id);
        if adopted_radio_id != source_radio_id {
            self.disconnect_all_sessions_for_radio(adopted_radio_id);
        }
        if new_public_key != source_public_key {
            self.drop_stale_vcontact(adopted_radio_id, source_public_key)?;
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
        self.teardown_active_connection(true, false, None, fx)
    }
}
