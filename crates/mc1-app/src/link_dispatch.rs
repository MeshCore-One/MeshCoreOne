use std::collections::VecDeque;

use crate::engine::{AppEngine, HandshakeStep};
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, Lq};
use crate::link_types::MeshRequestPriority;
use crate::radio_link::{
    CommandHandle, CommandOutput, LinkEffect, OutboundRoomPeer, RouteRepairPolicy,
};
use crate::remote_cli::CliRequestId;
use crate::secret_store::RemoteOpId;
use crate::types::{EngineClock, EngineEffect, OpCompletion, PushEvent, TransportDirective};
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::codec::uuid_v5::unix_secs_to_ms;
use mc1_store::mc1_log;
use mc1_store::store::PendingRouteRestoreRow;
use meshcore::{Command, ContactType, FloodScopeKey, InboundPacket};
use tracing::Level;

fn record_first_err<V, E: Into<AppEngineError>>(
    slot: &mut Option<AppEngineError>,
    res: Result<V, E>,
) {
    if let Err(err) = res {
        slot.get_or_insert_with(|| err.into());
    }
}

fn inbound_packet_push_event(packet: InboundPacket) -> Option<PushEvent> {
    match packet {
        InboundPacket::Battery(info) => Some(PushEvent::MeshBattery(info)),
        InboundPacket::TraceData(info) => Some(PushEvent::MeshTraceData(info)),
        InboundPacket::DiscoverResponse(resp) => Some(PushEvent::MeshDiscoverResponse(resp)),
        _ => None,
    }
}

fn flood_retry_completion(owner: CommandTag) -> Option<OpCompletion> {
    match owner {
        CommandTag::RemoteAdminQuery(op_id)
        | CommandTag::LoginStep {
            owner: LoginOwner::Remote(op_id),
            ..
        } => Some(OpCompletion::RemoteOpRetryingViaFlood { op_id }),
        _ => None,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum LoginOwner {
    Remote(RemoteOpId),
    Watchlist,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum LoginStep {
    Login,
    HealWrite,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum RemoteCliStep {
    Send(CliRequestId),
    FloodLogin,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum DmCommandStep {
    ResetPath,
    RoomRouteRepair,
    RepushContact,
    Submit,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum PendingRouteRestoreStep {
    GetContact,
    ApplyRestore,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum CommandTag {
    Handshake(HandshakeStep),
    Identity {
        for_reconnection: bool,
    },
    IdentityFlushPreImportQueue,
    SyncClockGetTime,
    SyncClockSetTime,
    SyncGetAutoAddConfig,
    SyncExportPrivateKey,
    SyncPendingRouteRestore {
        step: PendingRouteRestoreStep,
    },
    GetContacts {
        for_advert: bool,
    },
    LiveDiscoveryPathUpdate {
        public_key: [u8; 32],
    },
    FireAndForget(Option<&'static str>),
    GetChannelSingle,
    SyncPollNextMessage,
    SendDm {
        message_id: UuidBytes,
        pending_send_id: Option<UuidBytes>,
        step: DmCommandStep,
    },
    SendChannel {
        pending_send_id: UuidBytes,
    },
    RadioEraseFactoryReset {
        radio_id: RadioId,
    },
    LoginStep {
        owner: LoginOwner,
        step: LoginStep,
    },
    RemoteCli {
        prefix6: [u8; 6],
        step: RemoteCliStep,
    },
    RemoteAdminQuery(RemoteOpId),
    DiscoverPath(RemoteOpId),
    RoomStatus {
        room_membership_id: UuidBytes,
        manual: Option<RemoteOpId>,
    },
    WatchlistStep,
    SettingsLane,
    NodeConfig,
    RegionDiscovery {
        query_step: bool,
    },
    LocalRadioOp(RemoteOpId),
}

impl CommandTag {
    pub(crate) const fn is_sync_command(self) -> bool {
        matches!(
            self,
            Self::SyncClockGetTime
                | Self::SyncClockSetTime
                | Self::SyncGetAutoAddConfig
                | Self::SyncExportPrivateKey
                | Self::SyncPendingRouteRestore { .. }
                | Self::GetContacts { .. }
                | Self::GetChannelSingle
                | Self::SyncPollNextMessage
        )
    }
}

impl AppEngine {
    fn link_enqueue(
        &mut self,
        lq: &mut Lq,
        f: impl FnOnce(
            &mut crate::radio_link::RadioLink<CommandTag>,
        ) -> Result<
            (CommandHandle, Vec<LinkEffect<CommandTag>>),
            crate::link_types::SessionError,
        >,
    ) -> AppRes<CommandHandle> {
        let (_, link) = self.active_link_mut().ok_or(AppEngineError::NotConnected)?;
        let (h, eff) = f(link)?;
        lq.extend(eff);
        Ok(h)
    }

    pub(crate) fn enqueue_command_into(
        &mut self,
        tag: CommandTag,
        cmd: Command,
        clock: EngineClock,
        lq: &mut Lq,
    ) -> AppRes<CommandHandle> {
        self.enqueue_scoped_command_into(tag, cmd, None, clock, lq)
    }

    pub(crate) fn enqueue_room_command_into(
        &mut self,
        tag: CommandTag,
        cmd: Command,
        room_peer: OutboundRoomPeer,
        clock: EngineClock,
        lq: &mut Lq,
    ) -> AppRes<CommandHandle> {
        self.link_enqueue(lq, |l| l.enqueue(tag, cmd, None, Some(room_peer), clock))
    }

    pub(crate) fn enqueue_scoped_command_into(
        &mut self,
        tag: CommandTag,
        cmd: Command,
        flood_scope: Option<FloodScopeKey>,
        clock: EngineClock,
        lq: &mut Lq,
    ) -> AppRes<CommandHandle> {
        self.link_enqueue(lq, |l| l.enqueue(tag, cmd, flood_scope, None, clock))
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn enqueue_mesh_command_into(
        &mut self,
        tag: CommandTag,
        cmd: Command,
        priority: MeshRequestPriority,
        contact_type: Option<ContactType>,
        route_repair: RouteRepairPolicy,
        clock: EngineClock,
        lq: &mut Lq,
    ) -> AppRes<CommandHandle> {
        self.link_enqueue(lq, |l| {
            l.enqueue_mesh(tag, cmd, priority, contact_type, route_repair, clock)
        })
    }

    pub(crate) fn drain_link_effects(
        &mut self,
        initial: Vec<LinkEffect<CommandTag>>,
        clock: EngineClock,
        out: &mut Fx,
    ) -> AppRes {
        self.drain_link_queue(VecDeque::from(initial), clock, out)
    }

    pub(crate) fn flush_pending_cancels(&mut self, out: &mut Fx) {
        if let Some((generation, link)) = self.active_link_mut() {
            let cancels = link.drain_pending_cancels();
            out.extend(cancels.into_iter().map(|write_id| {
                EngineEffect::Transport(TransportDirective::CancelWrite {
                    generation,
                    write_id,
                })
            }));
        }
    }

    pub(crate) fn drain_link_queue(
        &mut self,
        mut lq: Lq,
        clock: EngineClock,
        out: &mut Fx,
    ) -> AppRes {
        let mut first_err: Option<AppEngineError> = None;
        while let Some(effect) = lq.pop_front() {
            let Some(generation) = self.active_link_generation() else {
                break;
            };
            self.flush_pending_cancels(out);
            match effect {
                LinkEffect::SendFrame { write_id, bytes } => {
                    out.push(EngineEffect::Transport(TransportDirective::SendFrame {
                        generation,
                        write_id,
                        bytes,
                    }));
                    record_first_err(&mut first_err, self.mark_dispatched_pending_sends());
                }
                LinkEffect::CommandFinished { owner, outcome } => {
                    let mut cx = Cx {
                        clock,
                        sq: &mut lq,
                        fx: out,
                    };
                    record_first_err(
                        &mut first_err,
                        self.handle_command_finished(owner, outcome, &mut cx),
                    );
                }
                LinkEffect::InboundPacket(packet) => {
                    let mut cx = Cx {
                        clock,
                        sq: &mut lq,
                        fx: out,
                    };
                    record_first_err(
                        &mut first_err,
                        self.handle_session_inbound_packet(&packet, &mut cx),
                    );
                    if let Some(ev) = inbound_packet_push_event(packet) {
                        out.push(EngineEffect::Push(ev));
                    }
                }
                LinkEffect::MeshRetryingViaFlood { owner } => {
                    if let Some(op) = flood_retry_completion(owner) {
                        out.push(EngineEffect::Op(op));
                    }
                }
                LinkEffect::RouteChanged {
                    public_key,
                    out_path_length,
                    out_path,
                } => {
                    if let Some(radio_id) = self.session().map(|s| s.radio_id) {
                        record_first_err(
                            &mut first_err,
                            self.persist_contact_route_and_notify(
                                radio_id,
                                PublicKey(public_key),
                                out_path_length,
                                &out_path,
                                out,
                            ),
                        );
                    }
                }
                LinkEffect::SavePendingRouteRestore {
                    public_key,
                    out_path_length,
                    out_path,
                } => {
                    if let Some(radio_id) = self.session().map(|s| s.radio_id) {
                        let row = PendingRouteRestoreRow {
                            radio_id: radio_id.0,
                            public_key,
                            out_path_length,
                            out_path,
                            created_at_ms: unix_secs_to_ms(clock.unix.0),
                        };
                        record_first_err(
                            &mut first_err,
                            self.store.save_pending_route_restore(&row),
                        );
                    }
                }
                LinkEffect::ClearPendingRouteRestore { public_key } => {
                    if let Some(radio_id) = self.session().map(|s| s.radio_id) {
                        record_first_err(
                            &mut first_err,
                            self.store
                                .delete_pending_route_restore(radio_id.0, &public_key),
                        );
                    }
                }
            }
        }
        self.flush_pending_cancels(out);
        first_err.map_or(Ok(()), Err)
    }

    fn handle_command_finished(&mut self, tag: CommandTag, out: CmdOut, cx: &mut Cx) -> AppRes {
        use CommandTag as T;
        match tag {
            T::Handshake(step) => self.on_handshake_step(step, out, cx.clock, cx.sq, cx.fx),
            T::Identity {
                for_reconnection: false,
            } => self.on_identity_prepare_finished(out, cx),
            T::Identity {
                for_reconnection: true,
            } => self.on_identity_import_finished(out, cx),
            T::IdentityFlushPreImportQueue => self.on_identity_pre_import_flush_finished(out, cx),
            T::SyncClockGetTime => self.on_sync_clock_get_time_finished(out, cx),
            T::SyncClockSetTime => self.on_sync_clock_set_time_finished(out, cx),
            T::SyncGetAutoAddConfig => self.on_sync_get_auto_add_config_finished(out, cx),
            T::SyncExportPrivateKey => self.on_sync_export_private_key_finished(out, cx),
            T::SyncPendingRouteRestore { step } => {
                self.on_sync_pending_route_restore_finished(step, out, cx)
            }
            T::GetContacts { for_advert: false } => self.on_sync_get_contacts_finished(out, cx),
            T::GetContacts { for_advert: true } => self.on_advert_get_contacts_finished(out, cx),
            T::LiveDiscoveryPathUpdate { public_key } => {
                self.on_live_discovery_path_update_finished(public_key, out, cx)
            }
            T::FireAndForget(label) => {
                if let (Some(msg), Err(err)) = (label, out) {
                    mc1_log!(Level::WARN, "background command failed", pub op = msg, pub error = %err);
                }
                Ok(())
            }
            T::GetChannelSingle => self.on_get_channel_single_finished(out, cx),
            T::SyncPollNextMessage => self.on_sync_poll_next_message_finished(out, cx),
            T::SendDm {
                message_id,
                pending_send_id,
                step,
            } => self.on_send_dm_step_finished(message_id, pending_send_id, step, out, cx),
            T::SendChannel { pending_send_id } => {
                self.on_send_channel_submit_finished(pending_send_id, out, cx)
            }
            T::RadioEraseFactoryReset { radio_id } => {
                self.on_factory_reset_finished(radio_id, out, cx.clock, cx.fx)
            }
            T::LoginStep { owner, step } => self.on_login_driver_callback(owner, step, out, cx),
            T::RemoteCli {
                prefix6,
                step: RemoteCliStep::Send(id),
            } => self.on_remote_cli_send_finished(prefix6, id, out, cx),
            T::RemoteCli {
                prefix6,
                step: RemoteCliStep::FloodLogin,
            } => self.on_remote_cli_flood_login_finished(prefix6, out, cx),
            T::RemoteAdminQuery(op_id) => self.on_remote_admin_query_finished(op_id, out, cx),
            T::DiscoverPath(op_id) => self.on_remote_admin_discover_path_finished(op_id, out, cx),
            T::RoomStatus {
                room_membership_id,
                manual,
            } => self.on_room_status_finished(room_membership_id, manual, out, cx),
            T::WatchlistStep => self.on_watchlist_step_finished(out, cx),
            T::SettingsLane => self.on_settings_lane_finished(out, cx),
            T::NodeConfig => self.on_node_config_finished(out, cx),
            T::RegionDiscovery { query_step: false } => {
                self.on_region_discovery_probe_finished(out, cx.clock, cx.fx);
                Ok(())
            }
            T::RegionDiscovery { query_step: true } => {
                self.on_region_discovery_query_step_finished(out, cx)
            }
            T::LocalRadioOp(op_id) => self.on_local_radio_op_finished(op_id, out, cx),
        }
    }

    pub(crate) fn on_export_private_key_finished(&mut self, out: CmdOut, fx: &mut Fx) -> AppRes {
        let Some(session) = self.session_mut() else {
            return Ok(());
        };
        let radio_id = match out {
            Ok(CommandOutput::Packet(InboundPacket::PrivateKey(raw64))) => {
                match meshcore::ExpandedPrivateKey::from_slice(&*raw64) {
                    Ok(key) => {
                        session.install_exported_private_key(key);
                        Some(session.radio_id)
                    }
                    Err(err) => {
                        mc1_log!(Level::WARN, "exported radio private key rejected", pub error = %err);
                        None
                    }
                }
            }
            Err(crate::link_types::SessionError::FeatureDisabled) => {
                session.mark_private_key_export_unsupported();
                None
            }
            Err(crate::link_types::SessionError::DeviceError { code })
                if code == meshcore::ErrorCode::UnsupportedCommand.as_byte() =>
            {
                session.mark_private_key_export_unsupported();
                None
            }
            _ => None,
        };
        if let Some(rid) = radio_id {
            self.reprocess_dm_rx_log_entries(rid, fx)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::link_types::WriteId;
    use crate::remote_login::tests::{clk, pk, ready_engine, send_frames};
    use crate::sync::{ActiveSyncRun, ActiveSyncWork, SyncRunStage};
    use meshcore::{CommandCode, ContactMessage, TextType};
    use zeroize::Zeroizing;

    #[test]
    fn drain_link_queue_and_with_sq_never_drop_send_frames_or_cancels_on_error() {
        let (_dir, store, mut e, _g, rid) = ready_engine();

        let mut fx_sq = Vec::new();
        let res_sq = e.with_sq(clk(1_000), &mut fx_sq, |this, cx| {
            let _ = this.enqueue_command_into(
                CommandTag::SyncClockGetTime,
                Command::GetTime,
                cx.clock,
                cx.sq,
            )?;
            Err(AppEngineError::InvalidState("injected"))
        });
        assert!(matches!(
            res_sq,
            Err(AppEngineError::InvalidState("injected"))
        ));
        let sent_sq = send_frames(&fx_sq);
        assert_eq!(sent_sq.len(), 1);
        assert_eq!(sent_sq[0].2, vec![CommandCode::GetTime.as_byte()]);

        let cancel_handle = e.active_link_mut().unwrap().1.handles_matching(|_| true)[0];
        let _ = e
            .active_link_mut()
            .unwrap()
            .1
            .cancel(cancel_handle, clk(1_005));

        e.session_mut().unwrap().sync.work = ActiveSyncWork::Ordinary(ActiveSyncRun {
            is_auto_resync_retry: false,
            stage: SyncRunStage::PollingMessages {
                anchor: clk(1_010).unix,
            },
            contacts_status: crate::types::SyncPhaseStatus::Clean,
            channels_status: crate::types::SyncPhaseStatus::Clean,
            messages_status: crate::types::SyncPhaseStatus::Skipped,
            failed_channel_indices: Vec::new(),
        });

        store.delete_device(rid.0).unwrap();

        let msg = ContactMessage {
            sender_public_key_prefix: [0x99; 6],
            path_length: 1,
            text_type: TextType::PlainText,
            sender_timestamp_secs: 1_700_000_050,
            signature: None,
            text: "trigger-fk-error".into(),
            snr_quarter_db: None,
        };
        let mut lq = Lq::new();
        lq.push_back(LinkEffect::SavePendingRouteRestore {
            public_key: pk(0x77),
            out_path_length: 1,
            out_path: vec![0xAA],
        });
        lq.push_back(LinkEffect::InboundPacket(
            InboundPacket::ContactMessageReceived(msg.clone()),
        ));
        lq.push_back(LinkEffect::CommandFinished {
            owner: CommandTag::SyncPollNextMessage,
            outcome: Ok(CommandOutput::Packet(
                InboundPacket::ContactMessageReceived(msg),
            )),
        });
        lq.push_back(LinkEffect::SendFrame {
            write_id: WriteId(999),
            bytes: Zeroizing::new(vec![0xAA, 0xBB]),
        });

        let mut fx_drain = Vec::new();
        let res_drain = e.drain_link_queue(lq, clk(1_010), &mut fx_drain);
        assert!(matches!(res_drain, Err(AppEngineError::Storage(_))));
        assert!(fx_drain.iter().any(|eff| matches!(
            eff,
            EngineEffect::Transport(TransportDirective::CancelWrite { .. })
        )));
        assert!(fx_drain.iter().any(|eff| matches!(
            eff,
            EngineEffect::Transport(TransportDirective::SendFrame { write_id, bytes, .. })
                if *write_id == WriteId(999) && bytes.as_slice() == [0xAA, 0xBB]
        )));
        assert!(
            e.active_link_mut()
                .unwrap()
                .1
                .handles_matching(|t| matches!(t, CommandTag::SyncPollNextMessage))
                .len()
                == 1
        );
    }
}
