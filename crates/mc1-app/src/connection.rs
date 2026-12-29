use crate::engine::{
    ActiveConnection, AppEngine, ConnectionLifecycle, HandshakeState, HandshakeStep,
};
use crate::error::{AppEngineError, AppRes, Cx, Fx, Lq};
use crate::link_dispatch::CommandTag;
use crate::link_types::SessionError;
use crate::radio_link::{CommandOutput, RadioLink};
use crate::types::{
    DirtyScopes, EngineClock, EngineConnectionState, EngineEffect, FLOOD_SCOPE_MIN_FIRMWARE_VERSION,
};
use mc1_codecs::{LinkGeneration, PublicKey, RadioId};
use mc1_store::backup::dto::{
    BroadcastDeliveryStatus, DmDeliveryStatus, MessageStatus, RadioEndpoint, ReactionStatus,
    RoomMessageStatus,
};
use mc1_store::store::PendingSendTarget;
use meshcore::{Command, DeviceCapabilities, SelfInfo};
use std::collections::VecDeque;

impl AppEngine {
    pub(crate) fn handle_transport_connected(
        &mut self,
        endpoint: Option<RadioEndpoint>,
        utc_offset_secs: Option<i32>,
        clock: EngineClock,
        effects: &mut Vec<EngineEffect>,
    ) -> Result<(), AppEngineError> {
        if self.active.is_some() {
            self.teardown_active_connection_inner(true, true, false, effects)?;
        }

        let generation = LinkGeneration(self.next_generation);
        self.next_generation = self.next_generation.saturating_add(1);

        let mut link = RadioLink::new(crate::radio_link::RadioLinkConfig::default());
        link.on_transport_connected();

        self.active = Some(ActiveConnection::new(
            generation,
            endpoint,
            utc_offset_secs,
            link,
        ));

        effects.push(EngineEffect::Push(
            crate::types::PushEvent::ConnectionStateChanged(EngineConnectionState::Handshaking {
                generation,
            }),
        ));

        let mut queue = VecDeque::new();
        self.enqueue_command_into(
            CommandTag::Handshake(HandshakeStep::QueryDevice),
            Command::QueryDevice,
            clock,
            &mut queue,
        )?;
        self.drain_link_queue(queue, clock, effects)?;
        Ok(())
    }

    fn take_handshake_state(&mut self) -> Option<HandshakeState> {
        let active = self.active.as_mut()?;
        match std::mem::replace(
            &mut active.lifecycle,
            ConnectionLifecycle::Handshaking(HandshakeState::DeviceInfo),
        ) {
            ConnectionLifecycle::Handshaking(state) => Some(state),
            other => {
                active.lifecycle = other;
                None
            }
        }
    }

    pub(crate) fn on_handshake_step(
        &mut self,
        step: HandshakeStep,
        outcome: Result<CommandOutput, SessionError>,
        clock: EngineClock,
        queue: &mut Lq,
        effects: &mut Vec<EngineEffect>,
    ) -> Result<(), AppEngineError> {
        match step {
            HandshakeStep::QueryDevice => match outcome {
                Ok(CommandOutput::Packet(meshcore::InboundPacket::DeviceInfo(caps))) => {
                    let Some(HandshakeState::DeviceInfo) = self.take_handshake_state() else {
                        return Ok(());
                    };
                    if let Some(a) = self.active.as_mut() {
                        a.lifecycle =
                            ConnectionLifecycle::Handshaking(HandshakeState::SelfInfo(caps));
                    }
                    self.enqueue_command_into(
                        CommandTag::Handshake(HandshakeStep::Start),
                        Command::Start { client_id: None },
                        clock,
                        queue,
                    )?;
                    Ok(())
                }
                Ok(_) | Err(_) => self.teardown_active_connection(true, false, effects),
            },
            HandshakeStep::Start => match outcome {
                Ok(CommandOutput::Packet(meshcore::InboundPacket::SelfInfo(self_info))) => {
                    let Some(HandshakeState::SelfInfo(caps)) = self.take_handshake_state() else {
                        return Ok(());
                    };
                    if caps.firmware_version >= FLOOD_SCOPE_MIN_FIRMWARE_VERSION {
                        if let Some(a) = self.active.as_mut() {
                            a.lifecycle = ConnectionLifecycle::Handshaking(
                                HandshakeState::FloodScopeReset(Box::new((caps, self_info))),
                            );
                        }
                        self.enqueue_command_into(
                            CommandTag::Handshake(HandshakeStep::FloodScopeReset),
                            Command::SetFloodScope { scope: None },
                            clock,
                            queue,
                        )?;
                        return Ok(());
                    }
                    if let Some(a) = self.active.as_mut() {
                        a.link.confirm_baseline_flood_scope();
                    }
                    self.finalize_handshake_registration(caps, self_info, clock, queue, effects)
                }
                Ok(_) | Err(_) => self.teardown_active_connection(true, false, effects),
            },
            HandshakeStep::FloodScopeReset => match outcome {
                Ok(_)
                | Err(
                    SessionError::FeatureDisabled
                    | SessionError::DeviceError { .. }
                    | SessionError::Timeout,
                ) => {
                    let Some(HandshakeState::FloodScopeReset(state)) = self.take_handshake_state()
                    else {
                        return Ok(());
                    };
                    let (caps, self_info) = *state;
                    self.finalize_handshake_registration(caps, self_info, clock, queue, effects)
                }
                Err(_) => self.teardown_active_connection(true, false, effects),
            },
        }
    }

    fn finalize_handshake_registration(
        &mut self,
        caps: DeviceCapabilities,
        self_info: SelfInfo,
        clock: EngineClock,
        queue: &mut Lq,
        effects: &mut Vec<EngineEffect>,
    ) -> Result<(), AppEngineError> {
        let result = self.commit_handshake_registration(caps, self_info, clock, queue, effects);
        if result.is_err() {
            let _ = self.teardown_active_connection(true, false, effects);
        }
        result
    }

    fn commit_handshake_registration(
        &mut self,
        caps: DeviceCapabilities,
        self_info: SelfInfo,
        clock: EngineClock,
        queue: &mut Lq,
        effects: &mut Vec<EngineEffect>,
    ) -> Result<(), AppEngineError> {
        let Some(endpoint) = self.active.as_ref().map(|a| a.endpoint.clone()) else {
            return Ok(());
        };

        let outcome =
            self.store
                .connect_radio(endpoint, &self_info, &caps, f64::from(clock.unix.0))?;
        let selected = outcome.device;
        if let Some(prev_pk) = outcome.previous_public_key
            && prev_pk != self_info.public_key
        {
            self.cleanup_rotated_identity_side_effects(
                RadioId(outcome.previous_radio_id.unwrap_or(selected.radio_id)),
                RadioId(selected.radio_id),
                PublicKey(prev_pk),
                PublicKey(self_info.public_key),
            )?;
        }

        let radio_id = RadioId(selected.radio_id);
        let public_key = PublicKey(self_info.public_key);
        let erase_in_progress = self.store.is_radio_erase_pending(radio_id.0)?;

        if let Some(active) = self.active.as_mut() {
            active.radio_id = Some(radio_id);
            active.public_key = Some(public_key);
            active.firmware_version = caps.firmware_version;
            active.firmware_version_string = caps.version.clone();
            active.max_contacts = caps.max_contacts;
            active.max_channels = caps.max_channels;
            active.client_repeat = caps.client_repeat;
            active.erase_in_progress = erase_in_progress;
            active.manufacturer_name = caps.model.clone();
        }

        self.start_established_session(
            radio_id,
            &mut Cx {
                clock,
                sq: queue,
                fx: effects,
            },
        )
    }

    pub(crate) fn start_established_session(&mut self, radio_id: RadioId, cx: &mut Cx) -> AppRes {
        self.seed_rx_log_caches(radio_id)?;
        self.run_startup_hydration(radio_id, cx.fx)?;
        self.start_connection_established_sync(cx)
    }

    pub(crate) fn run_startup_hydration(
        &mut self,
        radio_id: RadioId,
        fx: &mut Fx,
    ) -> Result<(), AppEngineError> {
        let mut queued_rows = Vec::new();
        let mut queued_room_posts = Vec::new();
        let mut mutated = false;
        for row in self.store.fetch_pending_sends(radio_id.0)? {
            match row.target {
                PendingSendTarget::TextSend {
                    message_id,
                    destination,
                } => {
                    let Some(msg) = self.store.fetch_message(message_id)? else {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    };
                    if msg.status.is_delivered()
                        || msg.status.is_failed()
                        || matches!(msg.status, MessageStatus::Received)
                    {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    }
                    let failed_status = if msg.channel_id.is_some() {
                        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
                    } else {
                        MessageStatus::DmOutgoing(DmDeliveryStatus::Failed)
                    };
                    if was_interrupted_in_flight(&row) {
                        self.store.delete_pending_send(row.id)?;
                        if !msg.status.is_sent()
                            && !self.store.has_pending_send(message_id)?
                            && self
                                .store
                                .update_message_status_unless_delivered_with_reaction(
                                    message_id,
                                    failed_status,
                                )?
                                .updated
                        {
                            mutated = true;
                            fx.push(EngineEffect::Push(
                                crate::types::PushEvent::MessageStatusResolved {
                                    message_id,
                                    status: failed_status,
                                    round_trip_time: None,
                                    timestamp_updated: false,
                                },
                            ));
                        }
                        continue;
                    }
                    if msg.status.is_sent()
                        && (destination.contact_id().is_some()
                            || row.attempt_count.unwrap_or(0) > 0)
                    {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    }
                    queued_rows.push(row);
                }
                PendingSendTarget::DatagramSend { message_id, .. } => {
                    let Some(msg) = self.store.fetch_message(message_id)? else {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    };
                    if msg.status.is_delivered()
                        || msg.status.is_failed()
                        || matches!(msg.status, MessageStatus::Received)
                    {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    }
                    let failed_status =
                        MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed);
                    if was_interrupted_in_flight(&row) {
                        self.store.delete_pending_send(row.id)?;
                        if !msg.status.is_sent()
                            && !self.store.has_pending_send(message_id)?
                            && self
                                .store
                                .update_message_status_unless_delivered_with_reaction(
                                    message_id,
                                    failed_status,
                                )?
                                .updated
                        {
                            mutated = true;
                            fx.push(EngineEffect::Push(
                                crate::types::PushEvent::MessageStatusResolved {
                                    message_id,
                                    status: failed_status,
                                    round_trip_time: None,
                                    timestamp_updated: false,
                                },
                            ));
                        }
                        continue;
                    }
                    if msg.status.is_sent() && row.attempt_count.unwrap_or(0) > 0 {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    }
                    queued_rows.push(row);
                }
                PendingSendTarget::ReactionSend {
                    reaction_id,
                    destination,
                } => {
                    let Some(reaction) = self.store.fetch_reaction(reaction_id)? else {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    };
                    if matches!(
                        reaction.status,
                        ReactionStatus::Incoming
                            | ReactionStatus::OutgoingDelivered
                            | ReactionStatus::OutgoingFailed
                    ) {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    }
                    if row.attempt_count.unwrap_or(0) > 0 || row.ack_deadline.is_some() {
                        self.store.delete_pending_send(row.id)?;
                        if reaction.status != ReactionStatus::OutgoingSent
                            && !self.store.has_pending_reaction_send(reaction_id)?
                            && let Some(update) = self.store.update_reaction_status(
                                reaction_id,
                                ReactionStatus::OutgoingFailed,
                            )?
                            && update.updated
                        {
                            mutated = true;
                            fx.push(EngineEffect::Push(
                                crate::types::PushEvent::ReactionStatusResolved {
                                    radio_id,
                                    reaction_id,
                                    message_id: update.message_id,
                                    status: ReactionStatus::OutgoingFailed,
                                    summary: update.summary,
                                    contact_id: destination.contact_id(),
                                    channel_id: destination.channel_id(),
                                },
                            ));
                        }
                        continue;
                    }
                    if reaction.status == ReactionStatus::OutgoingSent {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    }
                    queued_rows.push(row);
                }
                PendingSendTarget::RoomPostSend { room_message_id } => {
                    let Some(room_msg) = self.store.fetch_room_message(room_message_id)? else {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    };
                    if room_msg.status.is_failed()
                        || matches!(room_msg.status, RoomMessageStatus::Received)
                        || (room_msg.status.is_sent() && room_msg.ack_code.is_some())
                    {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    }
                    if was_interrupted_in_flight(&row) {
                        self.store.delete_pending_send(row.id)?;
                        if !room_msg.status.is_sent()
                            && !self.store.has_pending_room_post_send(room_message_id)?
                        {
                            self.store.update_room_message_status(
                                room_message_id,
                                BroadcastDeliveryStatus::Failed,
                                None,
                                None,
                            )?;
                            crate::room_server::emit_room_status(
                                fx,
                                room_msg.session_id,
                                room_message_id,
                                RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed),
                            );
                        }
                        continue;
                    }
                    if room_msg.status.is_sent() {
                        self.store.delete_pending_send(row.id)?;
                        continue;
                    }
                    queued_room_posts.push(crate::send_queue::QueuedRoomSend {
                        pending_send_id: Some(row.id),
                        session_id: room_msg.session_id,
                        message_id: room_message_id,
                        text: room_msg.text,
                        wire_timestamp: room_msg.timestamp,
                        wire_attempt_offset: 0,
                    });
                }
            }
        }
        if mutated {
            fx.push(EngineEffect::Dirty(DirtyScopes::MESSAGES));
        }

        if let Some(active) = self.active.as_mut() {
            active.send_queue.clear_for_hydration();
            for row in &queued_rows {
                active.send_queue.push_pending_send_row(row);
            }
            for post in queued_room_posts {
                active.send_queue.room_queue.push_back(post);
            }
        }
        Ok(())
    }
}

fn was_interrupted_in_flight(row: &mc1_store::store::PendingSendDto) -> bool {
    row.attempt_count.unwrap_or(0) > 0 || row.ack_deadline.is_some()
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::send_channel::{ActiveChannelSend, ChannelPayload};
    use crate::send_queue::QueuedChannelItem;
    use crate::types::{
        ConnectionPhase, EngineInput, PrivateKeyBytes, PushEvent, TransportDirective, WriteOutcome,
    };
    use mc1_codecs::{MonotonicMillis, UnixSeconds};
    use mc1_store::codec::uuid_v4::UuidBytes;
    use mc1_store::db::{SqliteStore, StoragePaths};
    use mc1_store::store::rooms::{REMOTE_NODE_ROLE_ROOM_SERVER, ROOM_PERMISSION_READ_WRITE};
    use meshcore::{
        CommandCode, ContactFlags, ContactType, MeshContact, MeshPath, ResponseCode, encode_command,
    };
    use std::sync::Arc;

    pub(crate) fn clk(ms: u64) -> EngineClock {
        EngineClock {
            monotonic: MonotonicMillis(ms),
            unix: UnixSeconds(1_700_000_000 + (ms / 1_000) as u32),
        }
    }

    fn pk(seed: u8) -> [u8; 32] {
        let mut b = [seed; 32];
        b[0] = seed;
        b[1] = seed.wrapping_add(1);
        b
    }

    fn uid(seed: u8) -> UuidBytes {
        [seed; 16]
    }

    pub(crate) fn send_frames(
        fx: &[EngineEffect],
    ) -> Vec<(LinkGeneration, crate::WriteId, Vec<u8>)> {
        fx.iter()
            .filter_map(|e| match e {
                EngineEffect::Transport(TransportDirective::SendFrame {
                    generation,
                    write_id,
                    bytes,
                }) => Some((*generation, *write_id, bytes.as_slice().to_vec())),
                _ => None,
            })
            .collect()
    }

    fn self_info_frame(public_key: [u8; 32], name: &str) -> Vec<u8> {
        self_info_frame_with_other_params(public_key, name, [0u8; 4])
    }

    fn self_info_frame_with_other_params(
        public_key: [u8; 32],
        name: &str,
        other_params: [u8; 4],
    ) -> Vec<u8> {
        let mut f = vec![ResponseCode::SelfInfo.as_byte(), 1, 20, 22];
        f.extend_from_slice(&public_key);
        f.extend_from_slice(&[0u8; 8]);
        f.extend_from_slice(&other_params);
        f.extend_from_slice(&910_525u32.to_le_bytes());
        f.extend_from_slice(&62_500u32.to_le_bytes());
        f.extend_from_slice(&[11, 5]);
        f.extend_from_slice(name.as_bytes());
        f
    }

    fn device_info_frame(fw: u8, max_channels: u8) -> Vec<u8> {
        let mut dev = vec![
            ResponseCode::DeviceInfo.as_byte(),
            fw,
            50,
            max_channels,
            0,
            0,
            0,
            0,
        ];
        dev.extend_from_slice(b"2026        ");
        dev.extend_from_slice(b"Test                                    ");
        dev.extend_from_slice(b"v1.19.0             ");
        dev
    }

    fn channel_info_frame(index: u8, name: &str, secret: [u8; 16]) -> Vec<u8> {
        let mut f = vec![ResponseCode::ChannelInfo.as_byte(), index];
        let mut name_buf = [0u8; 32];
        let bytes = name.as_bytes();
        name_buf[..bytes.len()].copy_from_slice(bytes);
        f.extend_from_slice(&name_buf);
        f.extend_from_slice(&secret);
        f
    }

    fn sent_frame(is_flood: u8, ack: [u8; 4], est_timeout_ms: u32) -> Vec<u8> {
        let mut f = vec![ResponseCode::MessageSent.as_byte(), is_flood];
        f.extend_from_slice(&ack);
        f.extend_from_slice(&est_timeout_ms.to_le_bytes());
        f
    }

    pub(crate) fn ack_writes(e: &mut AppEngine, fx: &[EngineEffect], ms: u64) {
        for (generation, write_id, _) in send_frames(fx) {
            let _ = e.step(
                EngineInput::WriteCompleted {
                    generation,
                    write_id,
                    outcome: WriteOutcome::Acked,
                },
                clk(ms),
            );
        }
    }

    pub(crate) fn rx(
        e: &mut AppEngine,
        g: LinkGeneration,
        bytes: Vec<u8>,
        ms: u64,
    ) -> Vec<EngineEffect> {
        e.step(
            EngineInput::InboundFrame {
                generation: g,
                bytes,
            },
            clk(ms),
        )
        .unwrap()
    }

    fn drive_until_ready(
        e: &mut AppEngine,
        g: LinkGeneration,
        initial: Vec<EngineEffect>,
        flood_scope_disabled: bool,
        start_ms: u64,
    ) -> u64 {
        let mut pending: VecDeque<_> = send_frames(&initial).into();
        let mut ms = start_ms;
        while e
            .active()
            .is_some_and(|a| a.phase() != ConnectionPhase::Ready)
        {
            let (_, _, bytes) = pending.pop_front().expect("sync stalled");
            let cmd = CommandCode::from_byte(bytes[0]).unwrap();
            let replies = match cmd {
                CommandCode::SetFloodScope if flood_scope_disabled => {
                    vec![vec![ResponseCode::Disabled.as_byte()]]
                }
                CommandCode::GetTime => {
                    let mut f = vec![ResponseCode::CurrentTime.as_byte()];
                    f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                    vec![f]
                }
                CommandCode::GetAutoAddConfig => {
                    vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
                }
                CommandCode::GetContacts => {
                    vec![vec![ResponseCode::ContactStart.as_byte(), 0, 0, 0, 0], {
                        let mut f = vec![ResponseCode::ContactEnd.as_byte()];
                        f.extend_from_slice(&1_700_000_000u32.to_le_bytes());
                        f
                    }]
                }
                CommandCode::GetChannel => vec![channel_info_frame(0, "Public", [0x11; 16])],
                CommandCode::ExportPrivateKey => vec![vec![ResponseCode::Disabled.as_byte()]],
                CommandCode::GetMessage => vec![vec![ResponseCode::NoMoreMessages.as_byte()]],
                _ => vec![vec![ResponseCode::Ok.as_byte()]],
            };
            for r in replies {
                ms += 10;
                let fx = rx(e, g, r, ms);
                ack_writes(e, &fx, ms + 1);
                pending.extend(send_frames(&fx));
            }
        }
        ms
    }

    fn ready_engine(
        self_pk: [u8; 32],
        flood_scope_disabled: bool,
    ) -> (
        tempfile::TempDir,
        Arc<SqliteStore>,
        AppEngine,
        LinkGeneration,
        RadioId,
    ) {
        ready_engine_with_other_params(self_pk, [0u8; 4], flood_scope_disabled)
    }

    pub(crate) fn ready_engine_with_other_params(
        self_pk: [u8; 32],
        other_params: [u8; 4],
        flood_scope_disabled: bool,
    ) -> (
        tempfile::TempDir,
        Arc<SqliteStore>,
        AppEngine,
        LinkGeneration,
        RadioId,
    ) {
        let dir = tempfile::tempdir().unwrap();
        let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
        let mut e = AppEngine::new(Arc::clone(&store));
        let fx0 = e
            .step(
                EngineInput::TransportConnected {
                    endpoint: Some(RadioEndpoint::Bluetooth {
                        address: mc1_store::backup::dto::BluetoothAddress::CoreBluetoothUuid(
                            [1; 16],
                        ),
                        display_name: None,
                    }),
                    utc_offset_secs: None,
                },
                clk(0),
            )
            .unwrap();
        let g = send_frames(&fx0)[0].0;
        ack_writes(&mut e, &fx0, 1);
        let fx_dev = rx(&mut e, g, device_info_frame(14, 1), 10);
        ack_writes(&mut e, &fx_dev, 11);
        let fx_si = rx(
            &mut e,
            g,
            self_info_frame_with_other_params(self_pk, "Radio", other_params),
            20,
        );
        ack_writes(&mut e, &fx_si, 21);
        let _ = drive_until_ready(&mut e, g, fx_si, flood_scope_disabled, 30);
        let rid = e.active().unwrap().radio_id().unwrap();
        (dir, store, e, g, rid)
    }

    fn save_contact(
        store: &SqliteStore,
        rid: RadioId,
        peer_pk: [u8; 32],
        kind: ContactType,
    ) -> UuidBytes {
        let contact = MeshContact {
            public_key: peer_pk,
            contact_type: kind,
            flags: ContactFlags(0),
            out_path: MeshPath::flood(),
            advertised_name: "Peer".into(),
            last_advertisement_secs: 100,
            latitude_e6: 0,
            longitude_e6: 0,
            last_modified_secs: 100,
        };
        store.save_contact_from_frame(rid.0, &contact).unwrap();
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &peer_pk)
            .unwrap()
            .unwrap()
            .id
    }

    #[test]
    fn handshake_flood_scope_disabled_allows_dm_and_unscoped_channel_tx() {
        let (_dir, store, mut e, g, rid) = ready_engine(pk(0x11), true);
        let peer_id = save_contact(&store, rid, pk(0x22), ContactType::Chat);

        let dm_id = uid(0x31);
        let fx_dm = e
            .step(
                EngineInput::EnqueueDirectMessage {
                    message_id: dm_id,
                    contact_id: peer_id,
                    text: "hello-dm".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(2_000),
            )
            .unwrap();
        let dm_tx = send_frames(&fx_dm);
        assert_eq!(dm_tx.len(), 1);
        assert_eq!(dm_tx[0].2[0], CommandCode::SendMessage.as_byte());
        ack_writes(&mut e, &fx_dm, 2_001);
        let _ = rx(&mut e, g, sent_frame(0, [1, 2, 3, 4], 500), 2_005);
        assert_eq!(
            store.fetch_message(dm_id).unwrap().unwrap().status,
            MessageStatus::DmOutgoing(DmDeliveryStatus::Sent)
        );

        let ch_id = uid(0x32);
        let public_channel_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
        let fx_ch = e
            .step(
                EngineInput::EnqueueChannelMessage {
                    message_id: ch_id,
                    channel_id: public_channel_id,
                    text: "hello-channel".into(),
                    text_type: 0,
                    is_resend: false,
                    force_group_text: false,
                },
                clk(2_100),
            )
            .unwrap();
        let ch_tx = send_frames(&fx_ch);
        assert_eq!(ch_tx.len(), 1);
        assert_eq!(ch_tx[0].2[0], CommandCode::SendChannelMessage.as_byte());
        ack_writes(&mut e, &fx_ch, 2_101);
        let _ = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_105);
        assert_eq!(
            store.fetch_message(ch_id).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
        );
    }

    #[test]
    fn switchover_isolates_live_discovery_re_enables_path_updates_and_gates_enqueues() {
        let (_dir, store, mut e, g, rid1) = ready_engine(pk(0x11), false);
        let peer_bg = pk(0x41);
        let peer_path = pk(0x42);
        let peer_sw = pk(0x43);
        let c1 = save_contact(&store, rid1, pk(0x44), ContactType::Chat);

        let mut adv_pkt = vec![ResponseCode::Advertisement.as_byte()];
        adv_pkt.extend_from_slice(&peer_path);
        let _ = rx(&mut e, g, adv_pkt, 900);
        assert!(
            e.active()
                .unwrap()
                .live_discovery
                .next_deadline(true, true)
                .is_some()
        );

        let _ = e
            .step(EngineInput::AppDidEnterBackground, clk(1_000))
            .unwrap();
        let new_advert = |p: [u8; 32], name: &str| {
            let mut f = vec![ResponseCode::NewAdvertisement.as_byte()];
            let raw = encode_command(&Command::UpdateContact(MeshContact {
                public_key: p,
                contact_type: ContactType::Chat,
                flags: ContactFlags(0),
                out_path: MeshPath::flood(),
                advertised_name: name.into(),
                last_advertisement_secs: 100,
                latitude_e6: 0,
                longitude_e6: 0,
                last_modified_secs: 100,
            }))
            .unwrap()
            .0;
            f.extend_from_slice(&raw[1..]);
            f
        };
        let _ = rx(&mut e, g, new_advert(peer_bg, "BgPeer"), 1_100);
        assert_eq!(store.fetch_discovered_nodes(rid1.0).unwrap().len(), 1);

        let new_priv = [0x5Au8; 64];
        let mut scalar = [0u8; 32];
        scalar.copy_from_slice(&new_priv[..32]);
        let new_pk = curve25519_dalek::edwards::EdwardsPoint::mul_base_clamped(scalar)
            .compress()
            .to_bytes();
        let mut ghost = store.fetch_device_by_radio_id(rid1.0).unwrap().unwrap();
        ghost.radio_id = uid(0x99);
        ghost.public_key = new_pk.to_vec();
        ghost.node_name = "Ghost".into();
        ghost.endpoints.clear();
        ghost.pairing_state = mc1_store::backup::dto::PairingState::Ghost;
        store.save_device(&ghost).unwrap();
        let ghost_rid = RadioId(ghost.radio_id);
        assert_ne!(ghost_rid, rid1);
        let fx_sw = e
            .step(
                EngineInput::ImportIdentityKey {
                    private_key: PrivateKeyBytes(new_priv),
                },
                clk(2_000),
            )
            .unwrap();
        ack_writes(&mut e, &fx_sw, 2_001);

        let fx_drop = rx(&mut e, g, new_advert(peer_sw, "StaleSw"), 2_050);
        assert!(send_frames(&fx_drop).is_empty());
        let mut path_pkt = vec![ResponseCode::PathUpdate.as_byte()];
        path_pkt.extend_from_slice(&peer_path);
        let fx_drop_path = rx(&mut e, g, path_pkt.clone(), 2_055);
        assert!(send_frames(&fx_drop_path).is_empty());
        assert_eq!(store.fetch_discovered_nodes(rid1.0).unwrap().len(), 1);
        assert!(matches!(
            e.step(
                EngineInput::EnqueueDirectMessage {
                    message_id: uid(0x51),
                    contact_id: c1,
                    text: "blocked".into(),
                    text_type: 0,
                    reply_to_id: None,
                    is_resend: false,
                    is_single_attempt: false,
                },
                clk(2_060),
            ),
            Err(crate::StepError {
                error: AppEngineError::NotConnected,
                ..
            })
        ));
        let public_channel_id = store.fetch_channel_by_index(rid1.0, 0).unwrap().unwrap().id;
        assert!(matches!(
            e.step(
                EngineInput::EnqueueChannelMessage {
                    message_id: uid(0x52),
                    channel_id: public_channel_id,
                    text: "blocked-ch".into(),
                    text_type: 0,
                    is_resend: false,
                    force_group_text: false,
                },
                clk(2_070),
            ),
            Err(crate::StepError {
                error: AppEngineError::NotConnected,
                ..
            })
        ));

        let fx_flush = rx(
            &mut e,
            g,
            vec![ResponseCode::NoMoreMessages.as_byte()],
            2_090,
        );
        ack_writes(&mut e, &fx_flush, 2_091);
        let fx_ok = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_100);
        ack_writes(&mut e, &fx_ok, 2_101);
        let fx_si2 = rx(&mut e, g, self_info_frame(new_pk, "NewName"), 2_110);
        ack_writes(&mut e, &fx_si2, 2_111);
        let ms = drive_until_ready(&mut e, g, fx_si2, false, 2_130);

        let rid2 = e.active().unwrap().radio_id().unwrap();
        assert_ne!(rid1, rid2);
        assert!(store.fetch_discovered_nodes(rid2.0).unwrap().is_empty());
        assert!(
            e.active()
                .unwrap()
                .live_discovery
                .next_deadline(true, true)
                .is_none()
        );
        assert_eq!(e.active().unwrap().node_name(), "NewName");

        let fx_path2 = rx(&mut e, g, path_pkt, ms + 50);
        assert!(
            send_frames(&fx_path2)
                .iter()
                .any(|(_, _, b)| b[0] == CommandCode::GetContactByKey.as_byte())
        );

        let _ = rx(&mut e, g, self_info_frame(new_pk, "Renamed"), ms + 80);
        assert_eq!(e.active().unwrap().node_name(), "Renamed");

        e.active.as_mut().unwrap().erase_in_progress = true;
        let rx_log_pkt = vec![
            ResponseCode::LogData.as_byte(),
            20,
            (-70i8) as u8,
            0x15,
            0x00,
            0x01,
            0x02,
            0x03,
        ];
        let fx_rx = rx(&mut e, g, rx_log_pkt, ms + 100);
        assert!(
            !fx_rx
                .iter()
                .any(|ev| matches!(ev, EngineEffect::Push(PushEvent::RxLogEntryRecorded { .. })))
        );
    }

    #[test]
    fn channel_send_permanent_wire_error_fails_terminally_without_parking() {
        let (_dir, store, mut e, g, rid) = ready_engine(pk(0x11), false);
        let bad_mid = uid(0x61);
        let good_mid = uid(0x62);
        let bad_ps = uid(0x63);
        let good_ps = uid(0x64);
        let public_channel_id = store.fetch_channel_by_index(rid.0, 0).unwrap().unwrap().id;
        for (mid, ps, text) in [(bad_mid, bad_ps, "bad"), (good_mid, good_ps, "after-bad")] {
            let mut msg = crate::send_queue::outgoing_message_dto(
                mid,
                rid,
                text.into(),
                100,
                MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Pending),
            );
            msg.channel_id = Some(public_channel_id);
            store.save_message(&msg).unwrap();
            store
                .insert_pending_send_assigning_sequence(&mc1_store::store::PendingSendDto {
                    id: ps,
                    radio_id: rid.0,
                    target: PendingSendTarget::TextSend {
                        message_id: mid,
                        destination: mc1_store::store::PendingSendDestination::Channel(
                            public_channel_id,
                        ),
                    },
                    is_resend: false,
                    is_single_attempt: false,
                    message_text: String::new(),
                    message_timestamp: 0,
                    local_node_name: Some("Radio".into()),
                    sequence: 0,
                    enqueued_at: 100.0,
                    attempt_count: Some(0),
                    next_wire_attempt: 0,
                    ack_codes: None,
                    ack_sent_at: None,
                    ack_deadline: None,
                })
                .unwrap();
        }
        e.active
            .as_mut()
            .unwrap()
            .send_queue
            .channel_queue
            .push_back(QueuedChannelItem {
                pending_send_id: good_ps,
                kind: crate::send_queue::ChannelItemKind::Message {
                    message_id: good_mid,
                },
                channel_id: public_channel_id,
                local_node_name: Some("Radio".into()),
                is_resend: false,
                refresh_mco_nonce: false,
            });
        let ch = ActiveChannelSend {
            item: QueuedChannelItem {
                pending_send_id: bad_ps,
                kind: crate::send_queue::ChannelItemKind::Message {
                    message_id: bad_mid,
                },
                channel_id: public_channel_id,
                local_node_name: Some("Radio".into()),
                is_resend: false,
                refresh_mco_nonce: false,
            },
            slot_index: 0,
            payload: ChannelPayload::Datagram {
                data_type: 1,
                payload: vec![0xAA; 300],
            },
            timestamp_updated: false,
            flood_scope: None,
            pool_backoff_retries: 0,
            pool_backoff_deadline: None,
            handle: None,
        };
        let mut fx = Vec::new();
        e.with_sq(clk(2_000), &mut fx, |this, cx| {
            this.submit_channel_send(ch, cx)
        })
        .unwrap();
        assert_eq!(
            store.fetch_message(bad_mid).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Failed)
        );
        let sent = send_frames(&fx);
        assert_eq!(sent.len(), 1);
        assert_eq!(sent[0].2[0], CommandCode::SendChannelMessage.as_byte());
        ack_writes(&mut e, &fx, 2_001);
        let _ = rx(&mut e, g, vec![ResponseCode::Ok.as_byte()], 2_005);
        assert_eq!(
            store.fetch_message(good_mid).unwrap().unwrap().status,
            MessageStatus::ChannelOutgoing(BroadcastDeliveryStatus::Sent)
        );
    }

    #[test]
    fn flood_started_room_post_avoids_double_flood_and_keeps_direct_retries() {
        let (_dir, store, mut e, g, rid) = ready_engine(pk(0x11), false);
        let room_pk = pk(0x77);
        let _ = save_contact(&store, rid, room_pk, ContactType::Room);
        let session = store
            .reuse_or_create_remote_node_session(
                &mc1_store::store::rooms::RoomSessionPresentation {
                    radio_id: rid.0,
                    public_key: room_pk.to_vec(),
                    name: "Room".into(),
                    role: REMOTE_NODE_ROLE_ROOM_SERVER,
                    latitude: 0.0,
                    longitude: 0.0,
                },
            )
            .unwrap();
        let sid = session.id;
        store
            .update_remote_node_session_login(
                sid,
                ROOM_PERMISSION_READ_WRITE,
                Some(1_700_000_000.0),
            )
            .unwrap();
        e.mark_session_connected(sid);

        let m_fail = uid(0x81);
        let fx_a0 = e
            .step(
                EngineInput::SendRoomMessage {
                    op_id: crate::RemoteOpId(1),
                    session_id: sid,
                    message_id: m_fail,
                    text: "flood-fail".into(),
                },
                clk(3_000),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_a0)[0].2[0],
            CommandCode::SendMessage.as_byte()
        );
        ack_writes(&mut e, &fx_a0, 3_003);
        let _ = rx(&mut e, g, sent_frame(1, [0xA1; 4], 400), 3_005);
        let dl = e.next_deadline().unwrap();
        let fx_repair = e.step(EngineInput::Tick, clk(dl.0 + 1)).unwrap();
        assert_eq!(
            send_frames(&fx_repair)[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        ack_writes(&mut e, &fx_repair, dl.0 + 2);
        let _ = rx(&mut e, g, sent_frame(1, [0xA2; 4], 400), dl.0 + 5);
        let dl2 = e.next_deadline().unwrap();
        let fx_repair_retry = e.step(EngineInput::Tick, clk(dl2.0 + 1)).unwrap();
        assert_eq!(
            send_frames(&fx_repair_retry)[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        ack_writes(&mut e, &fx_repair_retry, dl2.0 + 2);
        let _ = rx(&mut e, g, sent_frame(1, [0xA3; 4], 400), dl2.0 + 5);
        let dl3 = e.next_deadline().unwrap();
        let fx_timeout = e.step(EngineInput::Tick, clk(dl3.0 + 1)).unwrap();
        assert!(
            send_frames(&fx_timeout).is_empty(),
            "flood-started room post must not send a second flood after failed RequestStatus"
        );
        assert_eq!(
            store.fetch_room_message(m_fail).unwrap().unwrap().status,
            RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Failed)
        );

        let m_ok = uid(0x82);
        let mut t = dl3.0 + 1_000;
        let fx_b0 = e
            .step(
                EngineInput::SendRoomMessage {
                    op_id: crate::RemoteOpId(2),
                    session_id: sid,
                    message_id: m_ok,
                    text: "flood-then-direct".into(),
                },
                clk(t),
            )
            .unwrap();
        assert_eq!(
            send_frames(&fx_b0)[0].2[0],
            CommandCode::SendMessage.as_byte()
        );
        ack_writes(&mut e, &fx_b0, t + 1);
        let _ = rx(&mut e, g, sent_frame(1, [0xB0; 4], 400), t + 5);

        let dl = e.next_deadline().unwrap();
        t = dl.0 + 1;
        let fx_req = e.step(EngineInput::Tick, clk(t)).unwrap();
        assert_eq!(
            send_frames(&fx_req)[0].2[0],
            CommandCode::SendStatusRequest.as_byte()
        );
        ack_writes(&mut e, &fx_req, t + 1);
        let _ = rx(&mut e, g, sent_frame(1, [0xB1; 4], 400), t + 5);
        let mut status_frame = vec![ResponseCode::StatusResponse.as_byte(), 0];
        status_frame.extend_from_slice(&room_pk[..6]);
        status_frame.extend_from_slice(&[0u8; 60]);
        let fx_st = rx(&mut e, g, status_frame, t + 10);
        assert_eq!(
            send_frames(&fx_st)[0].2[0],
            CommandCode::SendMessage.as_byte()
        );
        ack_writes(&mut e, &fx_st, t + 11);
        let _ = rx(&mut e, g, sent_frame(0, [0xC1; 4], 400), t + 15);

        for attempt_tag in [0xC2u8, 0xC3, 0xC4] {
            let dl = e.next_deadline().unwrap();
            t = dl.0 + 1;
            let fx_retry = e.step(EngineInput::Tick, clk(t)).unwrap();
            let frames = send_frames(&fx_retry);
            assert_eq!(frames.len(), 1);
            assert_eq!(frames[0].2[0], CommandCode::SendMessage.as_byte());
            ack_writes(&mut e, &fx_retry, t + 1);
            let _ = rx(&mut e, g, sent_frame(0, [attempt_tag; 4], 400), t + 5);
        }

        let mut ack_pkt = vec![ResponseCode::Ack.as_byte()];
        ack_pkt.extend_from_slice(&[0xC4; 4]);
        ack_pkt.extend_from_slice(&120u32.to_le_bytes());
        let _ = rx(&mut e, g, ack_pkt, t + 20);
        let ok_room = store.fetch_room_message(m_ok).unwrap().unwrap();
        assert_eq!(
            ok_room.status,
            RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent)
        );
        assert_eq!(ok_room.ack_code, Some(u32::from_le_bytes([0xC4; 4])));
    }
}
