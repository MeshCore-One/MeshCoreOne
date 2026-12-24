use std::collections::VecDeque;

use crate::engine::{AppEngine, HandshakeStep};
use crate::error::{AppEngineError, AppRes, CmdOut, Cx, Fx, Lq};
use crate::link_types::MeshRequestPriority;
use crate::radio_link::{CommandHandle, CommandOutput, LinkEffect, RouteRepairPolicy};
use crate::remote_cli::CliRequestId;
use crate::secret_store::RemoteOpId;
use crate::types::{EngineClock, EngineEffect, OpCompletion, PushEvent, TransportDirective};
use mc1_codecs::{PublicKey, RadioId};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::mc1_log;
use meshcore::{Command, ContactType, FloodScopeKey, InboundPacket};
use tracing::Level;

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
pub(crate) enum CommandTag {
    Handshake(HandshakeStep),
    Identity {
        for_reconnection: bool,
    },
    IdentityDrainOfflineQueue,
    SyncClockGetTime,
    SyncClockSetTime,
    SyncGetAutoAddConfig,
    SyncExportPrivateKey,
    SyncResetContactsIter {
        for_advert: bool,
        since_secs: Option<u32>,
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
    SyncRetryDrainMessage,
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
        session_id: UuidBytes,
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
                | Self::SyncResetContactsIter { .. }
                | Self::GetContacts { .. }
                | Self::GetChannelSingle
                | Self::SyncPollNextMessage
                | Self::SyncRetryDrainMessage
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
        let link = &mut self
            .active
            .as_mut()
            .ok_or(AppEngineError::NotConnected)?
            .link;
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

    pub(crate) fn enqueue_scoped_command_into(
        &mut self,
        tag: CommandTag,
        cmd: Command,
        flood_scope: Option<FloodScopeKey>,
        clock: EngineClock,
        lq: &mut Lq,
    ) -> AppRes<CommandHandle> {
        self.link_enqueue(lq, |l| l.enqueue(tag, cmd, flood_scope, clock.monotonic))
    }

    pub(crate) fn enqueue_raw_cli_command_into(
        &mut self,
        tag: CommandTag,
        command: &str,
        clock: EngineClock,
        lq: &mut Lq,
    ) -> AppRes<CommandHandle> {
        self.link_enqueue(lq, |l| l.enqueue_raw_cli(tag, command, clock.monotonic))
    }

    pub(crate) fn enqueue_poweroff_cli_into(
        &mut self,
        tag: CommandTag,
        clock: EngineClock,
        lq: &mut Lq,
    ) -> AppRes<CommandHandle> {
        self.link_enqueue(lq, |l| l.enqueue_poweroff_cli(tag, clock.monotonic))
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
            l.enqueue_mesh(
                tag,
                cmd,
                priority,
                contact_type,
                route_repair,
                clock.monotonic,
            )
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
        if let Some((generation, cancels)) = self
            .active
            .as_mut()
            .map(|a| (a.generation, a.link.drain_pending_cancels()))
        {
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
        while let Some(effect) = lq.pop_front() {
            let Some(generation) = self.active.as_ref().map(|a| a.generation) else {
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
                }
                LinkEffect::CommandFinished { owner, outcome } => {
                    self.handle_command_finished(
                        owner,
                        outcome,
                        &mut Cx {
                            clock,
                            sq: &mut lq,
                            fx: out,
                        },
                    )?;
                }
                LinkEffect::InboundPacket(packet) => {
                    self.handle_session_inbound_packet(
                        &packet,
                        &mut Cx {
                            clock,
                            sq: &mut lq,
                            fx: out,
                        },
                    )?;
                    match packet {
                        InboundPacket::Battery(info) => {
                            out.push(EngineEffect::Push(PushEvent::MeshBattery(info)));
                        }
                        InboundPacket::TraceData(info) => {
                            out.push(EngineEffect::Push(PushEvent::MeshTraceData(info)));
                        }
                        InboundPacket::DiscoverResponse(resp) => {
                            out.push(EngineEffect::Push(PushEvent::MeshDiscoverResponse(resp)));
                        }
                        _ => {}
                    }
                }
                LinkEffect::MeshRetryingViaFlood { owner } => match owner {
                    CommandTag::RemoteAdminQuery(op_id)
                    | CommandTag::LoginStep {
                        owner: LoginOwner::Remote(op_id),
                        ..
                    } => {
                        out.push(EngineEffect::Op(OpCompletion::RemoteOpRetryingViaFlood {
                            op_id,
                        }));
                    }
                    _ => {}
                },
                LinkEffect::RouteChanged {
                    public_key,
                    out_path_length,
                    out_path,
                } => {
                    if let Some(radio_id) = self.active.as_ref().and_then(|a| a.radio_id) {
                        self.persist_contact_route_and_notify(
                            radio_id,
                            PublicKey(public_key),
                            out_path_length,
                            &out_path,
                            out,
                        )?;
                    }
                }
            }
        }
        self.flush_pending_cancels(out);
        Ok(())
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
            T::IdentityDrainOfflineQueue => self.on_identity_drain_offline_queue_finished(out, cx),
            T::SyncClockGetTime => self.on_sync_clock_get_time_finished(out, cx),
            T::SyncClockSetTime => self.on_sync_clock_set_time_finished(out, cx),
            T::SyncGetAutoAddConfig => self.on_sync_get_auto_add_config_finished(out, cx),
            T::SyncExportPrivateKey => self.on_sync_export_private_key_finished(out, cx),
            T::SyncResetContactsIter {
                for_advert,
                since_secs,
            } => self.on_sync_reset_contacts_iter_finished(for_advert, since_secs, out, cx),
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
            T::SyncRetryDrainMessage => self.on_sync_retry_drain_message_finished(out, cx),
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
            T::RoomStatus { session_id, manual } => {
                self.on_room_status_finished(session_id, manual, out, cx)
            }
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
        let Some(a) = self.active.as_mut() else {
            return Ok(());
        };
        let radio_id = match out {
            Ok(CommandOutput::Packet(InboundPacket::PrivateKey(raw64))) => {
                match meshcore::ExpandedPrivateKey::from_slice(&*raw64) {
                    Ok(key) => {
                        a.rx_log.rebuild_dm_secrets(Some(&key));
                        a.radio_private_key = Some(key);
                        a.radio_id
                    }
                    Err(err) => {
                        mc1_log!(Level::WARN, "exported radio private key rejected", pub error = %err);
                        None
                    }
                }
            }
            Err(crate::link_types::SessionError::FeatureDisabled) => {
                a.private_key_export_unsupported = true;
                None
            }
            Err(crate::link_types::SessionError::DeviceError { code })
                if code == meshcore::ErrorCode::UnsupportedCommand.as_byte() =>
            {
                a.private_key_export_unsupported = true;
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
