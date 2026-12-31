use super::{
    CommandHandle, CommandOutput, LinkEffect, OutboundRoomPeer, RadioLink, RadioLinkConfig,
    RouteRepairPolicy,
};
use crate::link_types::{MeshRequestPriority, SessionError, WriteError, WriteId};
use crate::types::{EngineClock, RADIO_ERASE_REBOOT_GRACE_MS};
use mc1_codecs::{MonotonicMillis, UnixSeconds};
use meshcore::{
    Command, CommandCode, ContactType, ErrorCode, FLOOD_PATH_LEN_SENTINEL, FloodScopeKey,
    InboundPacket, ResponseCode, TextType,
};

const BASE_UNIX: u32 = 1_700_000_000;

struct TestHarness {
    link: RadioLink<u64>,
    now_ms: u64,
    unix_secs: u32,
    sent: Vec<(WriteId, Vec<u8>)>,
    finished: Vec<(u64, Result<CommandOutput, SessionError>)>,
    retrying_via_flood: Vec<u64>,
    route_changes: Vec<([u8; 32], u8, Vec<u8>)>,
    saved_route_restores: Vec<([u8; 32], u8, Vec<u8>)>,
    cleared_route_restores: Vec<[u8; 32]>,
}

impl TestHarness {
    fn new_unconfirmed() -> Self {
        let mut link = RadioLink::new(RadioLinkConfig::default());
        link.on_transport_connected();
        Self {
            link,
            now_ms: 0,
            unix_secs: BASE_UNIX,
            sent: Vec::new(),
            finished: Vec::new(),
            retrying_via_flood: Vec::new(),
            route_changes: Vec::new(),
            saved_route_restores: Vec::new(),
            cleared_route_restores: Vec::new(),
        }
    }

    fn clock(&self) -> EngineClock {
        EngineClock {
            monotonic: MonotonicMillis(self.now_ms),
            unix: UnixSeconds(self.unix_secs),
        }
    }

    fn new() -> Self {
        let mut h = Self::new_unconfirmed();
        let _ = h.enqueue(0, Command::SetFloodScope { scope: None }, None);
        h.ack_sent();
        h.deliver(vec![ResponseCode::Ok.as_byte()]);
        let _ = h.take_finished();
        h
    }

    fn record(&mut self, effects: Vec<LinkEffect<u64>>) {
        for e in effects {
            match e {
                LinkEffect::SendFrame { write_id, bytes } => {
                    self.sent.push((write_id, bytes.to_vec()))
                }
                LinkEffect::CommandFinished { owner, outcome } => {
                    self.finished.push((owner, outcome))
                }
                LinkEffect::InboundPacket(_) => {}
                LinkEffect::MeshRetryingViaFlood { owner } => {
                    self.retrying_via_flood.push(owner);
                }
                LinkEffect::RouteChanged {
                    public_key,
                    out_path_length,
                    out_path,
                } => self
                    .route_changes
                    .push((public_key, out_path_length, out_path)),
                LinkEffect::SavePendingRouteRestore {
                    public_key,
                    out_path_length,
                    out_path,
                } => self
                    .saved_route_restores
                    .push((public_key, out_path_length, out_path)),
                LinkEffect::ClearPendingRouteRestore { public_key } => {
                    self.cleared_route_restores.push(public_key);
                }
            }
        }
    }

    fn enqueue(&mut self, owner: u64, cmd: Command, scope: Option<FloodScopeKey>) -> CommandHandle {
        self.enqueue_with_room_peer(owner, cmd, scope, None)
    }

    fn enqueue_with_room_peer(
        &mut self,
        owner: u64,
        cmd: Command,
        scope: Option<FloodScopeKey>,
        room_peer: Option<OutboundRoomPeer>,
    ) -> CommandHandle {
        let (h, eff) = self
            .link
            .enqueue(owner, cmd, scope, room_peer, self.clock())
            .unwrap();
        self.record(eff);
        h
    }

    fn enqueue_mesh(
        &mut self,
        owner: u64,
        cmd: Command,
        priority: MeshRequestPriority,
        contact_type: Option<ContactType>,
    ) -> CommandHandle {
        self.enqueue_mesh_with_repair(owner, cmd, priority, contact_type, RouteRepairPolicy::None)
    }

    fn enqueue_mesh_with_repair(
        &mut self,
        owner: u64,
        cmd: Command,
        priority: MeshRequestPriority,
        contact_type: Option<ContactType>,
        route_repair: RouteRepairPolicy,
    ) -> CommandHandle {
        let (h, eff) = self
            .link
            .enqueue_mesh(
                owner,
                cmd,
                priority,
                contact_type,
                route_repair,
                self.clock(),
            )
            .unwrap();
        self.record(eff);
        h
    }

    fn deliver(&mut self, raw: Vec<u8>) {
        let eff = self.link.handle_inbound_frame(&raw, self.clock());
        self.record(eff);
    }

    fn complete_write(&mut self, write_id: WriteId, result: Result<(), WriteError>) {
        let eff = self
            .link
            .handle_write_completed(write_id, result, self.clock());
        self.record(eff);
    }

    fn ack_sent(&mut self) -> Vec<u8> {
        let (wid, bytes) = self.take_sent().into_iter().next().expect("sent frame");
        self.complete_write(wid, Ok(()));
        bytes
    }

    fn advance(&mut self, ms: u64) {
        self.now_ms += ms;
        let eff = self.link.handle_deadline_elapsed(self.clock());
        self.record(eff);
    }

    fn take_sent(&mut self) -> Vec<(WriteId, Vec<u8>)> {
        std::mem::take(&mut self.sent)
    }

    fn take_finished(&mut self) -> Vec<(u64, Result<CommandOutput, SessionError>)> {
        std::mem::take(&mut self.finished)
    }

    fn drive_fallback_login_to_flood(
        &mut self,
        owner: u64,
        pk: [u8; 32],
        password: &str,
        saved_path: &[u8],
        tags: [[u8; 4]; 3],
        retry_wait_ms: u64,
    ) {
        let _ = self.enqueue_mesh_with_repair(
            owner,
            Command::SendLogin {
                destination: pk,
                password: meshcore::Secret::new(password.into()),
            },
            MeshRequestPriority::Interactive,
            Some(ContactType::Repeater),
            RouteRepairPolicy::FallbackOnTimeout,
        );
        for tag in &tags[..2] {
            assert_eq!(self.ack_sent()[0], CommandCode::SendLogin.as_byte());
            self.deliver(sent_frame_route(0, *tag, 930));
            self.advance(retry_wait_ms);
        }
        assert_eq!(self.ack_sent()[0], CommandCode::GetContactByKey.as_byte());
        self.deliver(contact_frame_with_path(
            pk,
            "Hilltop",
            saved_path.len() as u8,
            saved_path,
        ));
        assert_eq!(self.ack_sent()[0], CommandCode::ResetPath.as_byte());
        self.deliver(vec![ResponseCode::Ok.as_byte()]);
        assert_eq!(self.ack_sent()[0], CommandCode::SendLogin.as_byte());
        self.deliver(sent_frame_route(1, tags[2], 980));
    }
}

fn switchover_info() -> meshcore::SelfInfo {
    meshcore::SelfInfo {
        advertisement_type: ContactType::Chat,
        tx_power: 20,
        max_tx_power: 22,
        public_key: [0x22; 32],
        latitude_e6: 0,
        longitude_e6: 0,
        other_params: meshcore::OtherParamsConfig {
            manual_add_contacts: false,
            telemetry_mode_base: 0,
            telemetry_mode_location: 0,
            telemetry_mode_environment: 0,
            advertisement_location_policy: 0,
            multi_acks: 0,
        },
        radio_frequency_khz: 915_000,
        radio_bandwidth_hz: 250_000,
        radio_spreading_factor: 11,
        radio_coding_rate: 5,
        name: "Switched".into(),
    }
}

fn dm_cmd(text: &str) -> Command {
    Command::SendText {
        destination_prefix: [0x44; 6],
        text: meshcore::Secret::new(text.into()),
        text_type: TextType::PlainText,
        attempt: 0,
        timestamp_secs: 100,
    }
}

fn ch_cmd(channel: u8, text: &str) -> Command {
    Command::SendChannelMessage {
        channel,
        text: text.into(),
        timestamp_secs: 10,
    }
}

fn contact_frame(seed: u8, name: &str) -> Vec<u8> {
    let mut f = vec![ResponseCode::Contact.as_byte()];
    f.extend_from_slice(&[seed; 32]);
    f.push(ContactType::Chat.as_byte());
    f.push(0);
    f.push(0xFF);
    f.extend_from_slice(&[0; 64]);
    let mut n = name.as_bytes().to_vec();
    n.resize(32, 0);
    f.extend_from_slice(&n);
    f.extend_from_slice(&[0; 16]);
    f
}

fn contact_frame_with_path(pk: [u8; 32], name: &str, path_len: u8, path: &[u8]) -> Vec<u8> {
    let mut f = vec![ResponseCode::Contact.as_byte()];
    f.extend_from_slice(&pk);
    f.push(ContactType::Repeater.as_byte());
    f.push(0);
    f.push(path_len);
    let mut p = path.to_vec();
    p.resize(64, 0);
    f.extend_from_slice(&p);
    let mut n = name.as_bytes().to_vec();
    n.resize(32, 0);
    f.extend_from_slice(&n);
    f.extend_from_slice(&[0; 16]);
    f
}

fn sent_frame(tag: [u8; 4], timeout_ms: u32) -> Vec<u8> {
    sent_frame_route(0, tag, timeout_ms)
}

fn sent_frame_route(route: u8, tag: [u8; 4], timeout_ms: u32) -> Vec<u8> {
    let mut f = vec![ResponseCode::MessageSent.as_byte(), route];
    f.extend_from_slice(&tag);
    f.extend_from_slice(&timeout_ms.to_le_bytes());
    f
}

fn login_ok_frame(prefix: [u8; 6], is_admin: bool) -> Vec<u8> {
    let mut f = vec![
        ResponseCode::LoginSuccess.as_byte(),
        if is_admin { 1 } else { 0 },
    ];
    f.extend_from_slice(&prefix);
    f.extend_from_slice(&[0u8; 4]);
    f.push(if is_admin { 3 } else { 0 });
    f.push(2);
    f
}

fn binary_resp(tag: [u8; 4], body: &[u8]) -> Vec<u8> {
    let mut f = vec![ResponseCode::BinaryResponse.as_byte(), 0];
    f.extend_from_slice(&tag);
    f.extend_from_slice(body);
    f
}

fn status_payload(posted: u16, post_push: u16) -> Vec<u8> {
    let mut p = vec![0u8; 48];
    p[0..2].copy_from_slice(&4000u16.to_le_bytes());
    p[40..42].copy_from_slice(&8i16.to_le_bytes());
    p.extend_from_slice(&posted.to_le_bytes());
    p.extend_from_slice(&post_push.to_le_bytes());
    p
}

fn status_frame(prefix: [u8; 6], body: &[u8]) -> Vec<u8> {
    let mut f = vec![ResponseCode::StatusResponse.as_byte(), 0];
    f.extend_from_slice(&prefix);
    f.extend_from_slice(body);
    f
}

#[test]
fn reboot_completes_on_write_and_run_cli_routes_prefix_and_poweroff() {
    let mut h = TestHarness::new();
    let _ = h.enqueue(1, Command::Reboot, None);
    let _ = h.ack_sent();
    assert!(h.take_finished().is_empty());
    h.advance(RADIO_ERASE_REBOOT_GRACE_MS);
    assert_eq!(h.take_finished(), vec![(1, Ok(CommandOutput::Unit))]);

    let _ = h.enqueue(
        2,
        Command::RunCli {
            command: meshcore::Secret::new("ver".into()),
        },
        None,
    );
    assert_eq!(h.take_sent()[0].1, b"\x4200|ver");
    h.deliver([&[ResponseCode::CliReply.as_byte()][..], b"00|v1.5"].concat());
    assert_eq!(
        h.take_finished(),
        vec![(2, Ok(CommandOutput::CliReply("v1.5".into())))]
    );

    let _ = h.enqueue(
        3,
        Command::RunCli {
            command: meshcore::Secret::new("poweroff".into()),
        },
        None,
    );
    assert_eq!(h.ack_sent(), b"\x42poweroff");
    assert!(h.take_finished().is_empty());
    h.advance(RADIO_ERASE_REBOOT_GRACE_MS);
    assert_eq!(h.take_finished(), vec![(3, Ok(CommandOutput::Unit))]);
}

#[test]
fn contacts_snapshot_completeness() {
    for (since_secs, start_total, seed, name, exp_total, exp_complete) in [
        (None, Some(5u8), 0x10u8, "Alice", Some(5u32), true),
        (None, Some(1), 0x12, "Carol", Some(1), true),
        (Some(50), Some(1), 0x11, "Bob", Some(1), false),
        (None, None, 0x13, "Dave", None, false),
    ] {
        let mut h = TestHarness::new();
        let _ = h.enqueue(1, Command::GetContacts { since_secs }, None);
        let _ = h.take_sent();
        if let Some(total) = start_total {
            h.deliver(vec![ResponseCode::ContactStart.as_byte(), total, 0, 0, 0]);
        }
        h.deliver(contact_frame(seed, name));
        h.deliver(vec![ResponseCode::ContactEnd.as_byte(), 60, 0, 0, 0]);
        let Ok(CommandOutput::Contacts(res)) = &h.take_finished()[0].1 else {
            panic!("{name}")
        };
        assert_eq!(
            (
                res.contacts.len(),
                res.reported_total,
                res.most_recent_lastmod,
                res.is_complete_snapshot
            ),
            (1, exp_total, Some(60), exp_complete),
            "{name}"
        );
    }
}

#[test]
fn auto_fetch_drains_immediately_and_waits_for_caller_get_message() {
    let mut h = TestHarness::new();
    let _ = h.link.set_auto_fetch(true, MonotonicMillis(h.now_ms));
    h.deliver(vec![ResponseCode::MessagesWaiting.as_byte()]);
    assert_eq!(h.take_sent()[0].1, vec![CommandCode::GetMessage.as_byte()]);
    let mut msg = vec![
        ResponseCode::ChannelMessageReceived.as_byte(),
        0,
        1,
        TextType::PlainText.as_byte(),
        1,
        0,
        0,
        0,
    ];
    msg.extend_from_slice(b"hi");
    h.deliver(msg);
    assert_eq!(h.take_sent()[0].1, vec![CommandCode::GetMessage.as_byte()]);
    h.deliver(vec![ResponseCode::NoMoreMessages.as_byte()]);
    assert!(h.take_sent().is_empty());

    let mut h2 = TestHarness::new();
    let _ = h2.link.set_auto_fetch(true, MonotonicMillis(h2.now_ms));
    let _ = h2.enqueue(1, Command::GetMessage, None);
    assert_eq!(h2.ack_sent()[0], CommandCode::GetMessage.as_byte());
    h2.deliver(vec![ResponseCode::MessagesWaiting.as_byte()]);
    assert!(h2.take_sent().is_empty());
    h2.deliver(vec![ResponseCode::NoMoreMessages.as_byte()]);
    assert_eq!(h2.take_sent()[0].1[0], CommandCode::GetMessage.as_byte());
}

#[test]
fn cli_trims_leading_spaces_and_handles_prefixes() {
    let mut h = TestHarness::new();
    for (owner, input, expected_wire, raw_reply, expected_text) in [
        (
            1,
            "   ver",
            b"\x4200|ver".as_slice(),
            b"00|v2.0".as_slice(),
            "v2.0",
        ),
        (
            2,
            " ab|clock",
            b"\x42ab|clock".as_slice(),
            b"ab|12:00".as_slice(),
            "12:00",
        ),
        (
            3,
            " ab|x",
            b"\x4201|ab|x".as_slice(),
            b"01|ok".as_slice(),
            "ok",
        ),
    ] {
        let _ = h.enqueue(
            owner,
            Command::RunCli {
                command: input.into(),
            },
            None,
        );
        assert_eq!(h.take_sent()[0].1, expected_wire, "{input}");
        h.deliver([&[ResponseCode::CliReply.as_byte()][..], raw_reply].concat());
        assert_eq!(
            h.take_finished(),
            vec![(owner, Ok(CommandOutput::CliReply(expected_text.into())))],
            "{input}"
        );
    }
}

#[test]
fn flood_scope_cache_transitions_and_import_private_key_disabled() {
    let mut h = TestHarness::new();
    let _ = h.enqueue(
        1,
        Command::ImportPrivateKey(meshcore::Secret::new([0x42; 64])),
        None,
    );
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::ImportPrivateKey.as_byte()
    );
    h.deliver(vec![ResponseCode::Disabled.as_byte()]);
    assert_eq!(
        h.take_finished(),
        vec![(1, Err(SessionError::FeatureDisabled))]
    );

    let scope = FloodScopeKey::Key([0xDD; 16]);
    let _ = h.enqueue(2, ch_cmd(1, "bad-state"), Some(scope));
    assert_eq!(h.take_sent()[0].1[0], CommandCode::SetFloodScope.as_byte());
    h.deliver(vec![
        ResponseCode::Error.as_byte(),
        ErrorCode::BadState.as_byte(),
    ]);
    assert!(h.take_sent().is_empty());
    assert_eq!(
        h.take_finished(),
        vec![(
            2,
            Err(SessionError::DeviceError {
                code: ErrorCode::BadState.as_byte()
            })
        )]
    );

    let _ = h.enqueue(3, ch_cmd(1, "unsupported"), Some(scope));
    assert_eq!(h.take_sent()[0].1[0], CommandCode::SetFloodScope.as_byte());
    h.deliver(vec![
        ResponseCode::Error.as_byte(),
        ErrorCode::UnsupportedCommand.as_byte(),
    ]);
    assert!(h.take_sent().is_empty());
    assert_eq!(
        h.take_finished(),
        vec![(
            3,
            Err(SessionError::DeviceError {
                code: ErrorCode::UnsupportedCommand.as_byte()
            })
        )]
    );

    let _ = h.enqueue(4, ch_cmd(1, "ok-caches"), Some(scope));
    assert_eq!(h.take_sent()[0].1[0], CommandCode::SetFloodScope.as_byte());
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(h.take_finished(), vec![(4, Ok(CommandOutput::Unit))]);

    let _ = h.enqueue(5, ch_cmd(1, "cached-hit"), Some(scope));
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(h.take_finished(), vec![(5, Ok(CommandOutput::Unit))]);

    let _ = h.enqueue(
        6,
        Command::SendChannelData {
            channel_index: 2,
            data_type: 0x0102,
            payload: meshcore::Secret::new(vec![1, 2]),
            path: meshcore::MeshPath::direct(1, vec![0x99]).unwrap(),
        },
        Some(FloodScopeKey::Unscoped),
    );
    assert_eq!(h.take_sent()[0].1[0], CommandCode::SetFloodScope.as_byte());
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let data_frame = h.take_sent();
    assert_eq!(
        (data_frame[0].1[0], data_frame[0].1[2]),
        (CommandCode::SendChannelData.as_byte(), 0xFF)
    );
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(h.take_finished(), vec![(6, Ok(CommandOutput::Unit))]);

    let _ = h.enqueue(7, ch_cmd(1, "clear-scope"), None);
    assert_eq!(
        h.take_sent()[0].1,
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    h.deliver(vec![
        ResponseCode::Error.as_byte(),
        ErrorCode::UnsupportedCommand.as_byte(),
    ]);
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(h.take_finished(), vec![(7, Ok(CommandOutput::Unit))]);

    let _ = h.enqueue(8, ch_cmd(1, "baseline-no-0x36"), None);
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendChannelMessage.as_byte()
    );
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(h.take_finished(), vec![(8, Ok(CommandOutput::Unit))]);
}

#[test]
fn cancel_active_mesh_unwedges_pending_write_and_detaches_in_flight() {
    let mut h = TestHarness::new();
    let h1 = h.enqueue_mesh(
        1,
        Command::RequestOwnerInfo {
            public_key: [0x11; 32],
        },
        MeshRequestPriority::Interactive,
        None,
    );
    let first_sent = h.take_sent();
    assert_eq!(first_sent[0].1[0], CommandCode::BinaryRequest.as_byte());

    let c1 = h.link.cancel(h1, h.clock());
    h.record(c1);
    assert_eq!(h.link.drain_pending_cancels(), vec![first_sent[0].0]);
    let _ = h.enqueue(2, Command::GetBattery, None);
    assert!(h.take_sent().is_empty());
    h.complete_write(first_sent[0].0, Err(WriteError::Rejected));
    assert_eq!(h.take_sent()[0].1, vec![CommandCode::GetBattery.as_byte()]);
    h.deliver(vec![ResponseCode::Battery.as_byte(), 0xD0, 0x0F]);
    assert!(matches!(
        &h.take_finished()[0],
        (2, Ok(CommandOutput::Packet(InboundPacket::Battery(b)))) if b.level_mv == 4048
    ));

    let h2 = h.enqueue_mesh(
        3,
        Command::RequestOwnerInfo {
            public_key: [0x22; 32],
        },
        MeshRequestPriority::Interactive,
        None,
    );
    let wid2 = h.take_sent()[0].0;
    let c2 = h.link.cancel(h2, h.clock());
    h.record(c2);
    let _ = h.enqueue_mesh(
        4,
        Command::RequestOwnerInfo {
            public_key: [0x33; 32],
        },
        MeshRequestPriority::Interactive,
        None,
    );
    h.complete_write(wid2, Ok(()));
    assert!(h.take_sent().is_empty());
    h.deliver(sent_frame([0xAA; 4], 500));
    assert_eq!(&h.take_sent()[0].1[1..33], &[0x33; 32]);
    h.deliver(sent_frame([0xBB; 4], 500));
    h.deliver(binary_resp([0xAA; 4], b"1.0\nStale\nNo"));
    assert!(h.take_finished().is_empty());
    h.deliver(binary_resp([0xBB; 4], b"1.9\nFresh\nOk"));
    assert!(matches!(
        &h.take_finished()[0],
        (4, Ok(CommandOutput::OwnerInfo(o))) if o.node_name == "Fresh"
    ));
}

#[test]
fn mesh_priority_retry_room_and_repeater_status_and_truncation() {
    let mut h = TestHarness::new();
    let (k1, k2, k3) = ([0x11; 32], [0x22; 32], [0x33; 32]);
    let _ = h.enqueue_mesh(
        1,
        Command::RequestStatus { public_key: k1 },
        MeshRequestPriority::Interactive,
        Some(ContactType::Room),
    );
    let h_bg = h.enqueue_mesh(
        2,
        Command::RequestOwnerInfo { public_key: k2 },
        MeshRequestPriority::Background,
        None,
    );
    let _ = h.enqueue_mesh(
        3,
        Command::RequestOwnerInfo { public_key: k3 },
        MeshRequestPriority::Interactive,
        None,
    );
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendStatusRequest.as_byte()
    );

    h.deliver(sent_frame([1; 4], 500));
    h.advance(2_999);
    assert!(h.take_sent().is_empty());
    h.advance(1);
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendStatusRequest.as_byte()
    );
    h.deliver(sent_frame([2; 4], 500));

    h.deliver(binary_resp([1; 4], &status_payload(7, 3)));
    let Ok(CommandOutput::Status(st)) = &h.take_finished()[0].1 else {
        panic!()
    };
    assert_eq!(
        (
            st.room_server_posted_count(),
            st.room_server_post_push_count(),
            st.rx_airtime()
        ),
        (Some(7), Some(3), 0)
    );

    assert_eq!(&h.take_sent()[0].1[1..33], &k3);
    let _ = h.link.cancel(h_bg, h.clock());
    h.deliver(sent_frame([3; 4], 500));
    h.deliver(binary_resp([3; 4], b"1.9\nRelay\nOps"));
    assert!(matches!(
        &h.take_finished()[0],
        (3, Ok(CommandOutput::OwnerInfo(o))) if o.node_name == "Relay"
    ));

    let mut rep56 = vec![0u8; 48];
    rep56.extend_from_slice(&42u32.to_le_bytes());
    rep56.extend_from_slice(&9u32.to_le_bytes());
    for (owner, frame, expected) in [
        (4u64, binary_resp([4; 4], &[0u8; 47]), None),
        (5, status_frame([0x11; 6], &[0u8; 48]), Some((0, 0))),
        (6, status_frame([0x11; 6], &rep56), Some((42, 9))),
    ] {
        let _ = h.enqueue_mesh(
            owner,
            Command::RequestStatus { public_key: k1 },
            MeshRequestPriority::Interactive,
            Some(ContactType::Repeater),
        );
        let _ = h.take_sent();
        h.deliver(sent_frame([owner as u8; 4], 500));
        h.deliver(frame);
        let done = h.take_finished();
        match expected {
            None => assert_eq!(done, vec![(owner, Err(SessionError::ParseError))]),
            Some((air, errs)) => assert!(matches!(
                &done[0],
                (id, Ok(CommandOutput::Status(s)))
                    if *id == owner
                        && s.rx_airtime() == air
                        && s.receive_errors() == errs
                        && s.room_server_posted_count().is_none()
            )),
        }
    }
}

#[test]
fn atomic_cancel_matching_cancels_only_matching_local_and_mesh_owners() {
    let mut h = TestHarness::new();
    let _ = h.enqueue(10, Command::GetBattery, None);
    let wid_local = h.take_sent()[0].0;
    let _ = h.enqueue(20, Command::GetTime, None);
    let _ = h.enqueue_mesh(
        11,
        Command::RequestOwnerInfo {
            public_key: [0x11; 32],
        },
        MeshRequestPriority::Interactive,
        None,
    );
    let _ = h.enqueue_mesh(
        21,
        Command::RequestOwnerInfo {
            public_key: [0x22; 32],
        },
        MeshRequestPriority::Interactive,
        None,
    );

    let eff = h.link.cancel_matching(|owner| owner < 20, h.clock());
    h.record(eff);
    assert_eq!(h.link.drain_pending_cancels(), vec![wid_local]);
    assert!(h.take_finished().is_empty());

    h.complete_write(wid_local, Err(WriteError::Rejected));
    let next = h.take_sent();
    assert_eq!(next.len(), 1);
    assert_eq!(next[0].1[0], CommandCode::GetTime.as_byte());
    h.deliver(vec![ResponseCode::Battery.as_byte(), 0xD0, 0x0F]);
    assert!(h.take_finished().is_empty());
    let mut time_pkt = vec![ResponseCode::CurrentTime.as_byte()];
    time_pkt.extend_from_slice(&77u32.to_le_bytes());
    h.deliver(time_pkt);
    assert!(matches!(
        &h.take_finished()[..],
        [(
            20,
            Ok(CommandOutput::Packet(InboundPacket::CurrentTime(77)))
        )]
    ));
    let mesh_next = h.take_sent();
    assert_eq!(mesh_next.len(), 1);
    assert_eq!(&mesh_next[0].1[1..33], &[0x22; 32]);
    h.deliver(sent_frame([0x22; 4], 500));
    h.deliver(binary_resp([0x22; 4], b"1.9\nAlive\nOk"));
    assert!(matches!(
        &h.take_finished()[..],
        [(21, Ok(CommandOutput::OwnerInfo(o)))] if o.node_name == "Alive"
    ));
}

#[test]
fn contacts_full_sync_marks_incomplete_after_mid_stream_parse_error() {
    let mut h = TestHarness::new();
    for (owner, corrupt, seed, name, exp_complete) in [
        (1u64, true, 0x21u8, "Alice", false),
        (2, false, 0x22, "Bob", true),
    ] {
        let _ = h.enqueue(owner, Command::GetContacts { since_secs: None }, None);
        let _ = h.take_sent();
        h.deliver(vec![ResponseCode::ContactStart.as_byte(), 5, 0, 0, 0]);
        h.deliver(contact_frame(seed, name));
        if corrupt {
            h.deliver(vec![ResponseCode::Contact.as_byte(), 0xFF]);
        }
        h.deliver(vec![ResponseCode::ContactEnd.as_byte(), 0, 0, 0, 0]);
        let Ok(CommandOutput::Contacts(res)) = &h.take_finished()[0].1 else {
            panic!("expected contacts")
        };
        assert_eq!(
            (
                res.contacts.len(),
                res.reported_total,
                res.is_complete_snapshot
            ),
            (1, Some(5), exp_complete)
        );
    }
}

#[test]
fn raw_cli_preserves_prefix_over_4_bytes_and_ignores_stray_replies() {
    let mut h = TestHarness::new();
    let _ = h.enqueue(
        1,
        Command::RunCli {
            command: meshcore::Secret::new("0A|ver".into()),
        },
        None,
    );
    assert_eq!(h.take_sent()[0].1, b"\x420A|ver");
    h.deliver([&[ResponseCode::CliReply.as_byte()][..], b"0B|wrong"].concat());
    assert!(h.take_finished().is_empty());
    h.deliver([&[ResponseCode::CliReply.as_byte()][..], b"0A|v1.19"].concat());
    assert_eq!(
        h.take_finished(),
        vec![(1, Ok(CommandOutput::CliReply("v1.19".into())))]
    );
}

#[test]
fn self_telemetry_requires_self_info_and_short_circuits_before_active_mesh() {
    let mut h = TestHarness::new();
    let _ = h.enqueue(1, Command::GetSelfTelemetry, None);
    let _ = h.take_sent();

    let mut peer_telem = vec![ResponseCode::TelemetryResponse.as_byte(), 0];
    peer_telem.extend_from_slice(&[0x99; 6]);
    peer_telem.extend_from_slice(&[1, 2, 3]);
    h.deliver(peer_telem);
    assert!(h.take_finished().is_empty());

    let mut self_info = vec![ResponseCode::SelfInfo.as_byte(), 1, 20, 22];
    self_info.extend_from_slice(&[0x11; 32]);
    self_info.extend_from_slice(&[0u8; 21]);
    self_info.extend_from_slice(b"Self");
    h.deliver(self_info);

    let _ = h.enqueue_mesh(
        2,
        Command::RequestTelemetry {
            public_key: [0x11; 32],
        },
        MeshRequestPriority::Interactive,
        None,
    );
    let mut self_telem = vec![ResponseCode::TelemetryResponse.as_byte(), 0];
    self_telem.extend_from_slice(&[0x11; 6]);
    self_telem.extend_from_slice(&[4, 5, 6]);
    h.deliver(self_telem);
    let finished = h.take_finished();
    assert_eq!((finished.len(), finished[0].0), (1, 1));
}

#[test]
fn request_regions_disables_auto_retransmit_and_reset_clears_in_flight_writes() {
    let mut h = TestHarness::new();
    let _ = h.enqueue_mesh(
        1,
        Command::RequestRegions {
            public_key: [0x55; 32],
            path: meshcore::MeshPath::direct(1, Vec::new()).unwrap(),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    assert_eq!(h.take_sent()[0].1[0], CommandCode::SendAnonReq.as_byte());
    h.deliver(sent_frame_route(1, [0x44; 4], 500));
    h.advance(9_999);
    assert!(h.take_finished().is_empty());
    h.advance(1);
    assert!(h.take_sent().is_empty());
    assert_eq!(h.take_finished(), vec![(1, Err(SessionError::Timeout))]);

    let _ = h.enqueue(2, Command::GetBattery, None);
    let wid = h.take_sent()[0].0;
    let retained = h.link.confirmed_flood_scope();
    h.link.reset_for_switchover(switchover_info(), retained);
    assert!(
        !h.link
            .on_transport_disconnected_observing(|_| ())
            .1
            .contains(&wid)
    );
}

#[test]
fn reset_for_switchover_preserves_flood_scope_and_resets_before_baseline_tx() {
    for scope in [FloodScopeKey::Key([0xAB; 16]), FloodScopeKey::Unscoped] {
        let mut h = TestHarness::new();
        let _ = h.enqueue(1, ch_cmd(0, "scoped"), Some(scope));
        assert_eq!(h.ack_sent()[0], CommandCode::SetFloodScope.as_byte());
        h.deliver(vec![ResponseCode::Ok.as_byte()]);
        assert_eq!(h.ack_sent()[0], CommandCode::SendChannelMessage.as_byte());
        h.deliver(vec![ResponseCode::Ok.as_byte()]);
        assert_eq!(h.take_finished(), vec![(1, Ok(CommandOutput::Unit))]);

        let retained = h.link.confirmed_flood_scope();
        h.link.reset_for_switchover(switchover_info(), retained);

        let _ = h.enqueue(2, dm_cmd("post-switchover dm"), None);
        assert_eq!(h.ack_sent(), vec![CommandCode::SetFloodScope.as_byte(), 0]);
        h.deliver(vec![ResponseCode::Ok.as_byte()]);
        assert_eq!(h.take_sent()[0].1[0], CommandCode::SendMessage.as_byte());
    }
}

#[test]
fn then_send_disabled_and_reboot_clears_scope_cache() {
    let mut h = TestHarness::new();
    let _ = h.enqueue(1, ch_cmd(0, "scoped"), Some(FloodScopeKey::Key([0xAB; 16])));
    assert_eq!(h.ack_sent()[0], CommandCode::SetFloodScope.as_byte());
    h.deliver(vec![ResponseCode::Disabled.as_byte()]);
    assert!(h.take_sent().is_empty());
    assert_eq!(
        h.take_finished(),
        vec![(1, Err(SessionError::FeatureDisabled))]
    );

    let _ = h.enqueue(
        2,
        Command::SetFloodScope {
            scope: Some(meshcore::Secret::new(FloodScopeKey::Key([0xCD; 16]))),
        },
        None,
    );
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(h.take_finished(), vec![(2, Ok(CommandOutput::Unit))]);

    let _ = h.enqueue(3, Command::FactoryReset, None);
    assert_eq!(h.ack_sent()[0], CommandCode::FactoryReset.as_byte());
    h.advance(RADIO_ERASE_REBOOT_GRACE_MS);
    assert_eq!(h.take_finished(), vec![(3, Ok(CommandOutput::Unit))]);

    let _ = h.enqueue(4, ch_cmd(0, "after"), Some(FloodScopeKey::Key([0xCD; 16])));
    assert_eq!(h.take_sent()[0].1[0], CommandCode::SetFloodScope.as_byte());
}

#[test]
fn login_and_request_timeout_floors_headrooms_and_send_budgets() {
    let mut h = TestHarness::new();
    let pk = [0x42; 32];
    let login = || Command::SendLogin {
        destination: pk,
        password: meshcore::Secret::new("pw".into()),
    };

    let _ = h.enqueue_mesh(1, login(), MeshRequestPriority::Interactive, None);
    let _ = h.take_sent();
    h.deliver(sent_frame_route(0, [1; 4], 930));
    h.advance(4_999);
    assert!(h.take_sent().is_empty() && h.take_finished().is_empty());
    h.advance(1);
    assert_eq!(h.take_sent()[0].1[0], CommandCode::SendLogin.as_byte());
    h.deliver(sent_frame_route(0, [2; 4], 930));
    h.advance(4_999);
    assert!(h.take_finished().is_empty());
    h.advance(1);
    assert_eq!(h.take_finished(), vec![(1, Err(SessionError::Timeout))]);

    for (owner, cmd, route, est_ms, wait_ms, expected_op) in [
        (
            2u64,
            login(),
            1u8,
            980u32,
            15_000u64,
            CommandCode::SendLogin.as_byte(),
        ),
        (
            3,
            Command::RequestStatus { public_key: pk },
            1,
            980,
            10_000,
            CommandCode::SendStatusRequest.as_byte(),
        ),
        (
            4,
            login(),
            1,
            50_000,
            40_000,
            CommandCode::SendLogin.as_byte(),
        ),
    ] {
        let _ = h.enqueue_mesh(
            owner,
            cmd,
            MeshRequestPriority::Interactive,
            Some(ContactType::Repeater),
        );
        let _ = h.take_sent();
        h.deliver(sent_frame_route(route, [owner as u8; 4], est_ms));
        h.advance(wait_ms - 1);
        assert!(h.take_sent().is_empty() && h.take_finished().is_empty());
        h.advance(1);
        assert_eq!(h.take_sent()[0].1[0], expected_op);
        h.deliver(sent_frame_route(route, [(owner as u8) + 10; 4], est_ms));
        h.advance(wait_ms - 1);
        assert!(h.take_finished().is_empty());
        h.advance(1);
        assert!(h.take_sent().is_empty());
        assert_eq!(h.take_finished(), vec![(owner, Err(SessionError::Timeout))]);
    }

    let _ = h.enqueue_mesh(
        5,
        Command::RequestStatus { public_key: pk },
        MeshRequestPriority::Background,
        Some(ContactType::Repeater),
    );
    let _ = h.take_sent();
    h.deliver(sent_frame_route(0, [6; 4], 930));
    h.advance(3_000);
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendStatusRequest.as_byte()
    );
    h.deliver(sent_frame_route(0, [7; 4], 930));
    h.advance(3_000);
    assert!(h.take_sent().is_empty());
    assert_eq!(h.take_finished(), vec![(5, Err(SessionError::Timeout))]);

    let _ = h.enqueue_mesh(
        6,
        Command::RequestStatus { public_key: pk },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    let _ = h.take_sent();
    h.deliver(sent_frame_route(0, [10; 4], 7_500));
    h.advance(14_999);
    assert!(h.take_sent().is_empty());
    h.advance(1);
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendStatusRequest.as_byte()
    );
    h.deliver(sent_frame_route(0, [11; 4], 7_500));
    h.advance(15_000);
    assert_eq!(
        h.take_sent()[0].1[0],
        CommandCode::SendStatusRequest.as_byte()
    );
    h.deliver(sent_frame_route(0, [12; 4], 7_500));
    h.advance(9_999);
    assert!(h.take_finished().is_empty());
    h.advance(1);
    assert!(h.take_sent().is_empty());
    assert_eq!(h.take_finished(), vec![(6, Err(SessionError::Timeout))]);

    let _ = h.enqueue_mesh(
        7,
        Command::DiscoverPath { destination: pk },
        MeshRequestPriority::Interactive,
        None,
    );
    let _ = h.take_sent();
    h.deliver(sent_frame_route(0, [13; 4], 2_000));
    h.advance(4_000);
    assert!(h.take_sent().is_empty());
    assert_eq!(h.take_finished(), vec![(7, Err(SessionError::Timeout))]);
}

#[test]
fn zero_hop_direct_policy_runs_inside_mesh_gate_and_rolls_back_on_completion_and_cancel() {
    let mut h = TestHarness::new();
    let pk_a = [0x51; 32];
    let pk_b = [0x52; 32];
    let zero_hop = meshcore::MeshPath::direct(1, Vec::new()).unwrap();

    let _ = h.enqueue_mesh(
        1,
        Command::RequestStatus { public_key: pk_a },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    let _ = h.take_sent();
    h.deliver(sent_frame_route(0, [1; 4], 1_000));

    let h_regions = h.enqueue_mesh_with_repair(
        2,
        Command::RequestRegions {
            public_key: pk_b,
            path: zero_hop.clone(),
        },
        MeshRequestPriority::Interactive,
        None,
        RouteRepairPolicy::ZeroHopDirect,
    );
    assert!(
        h.take_sent().is_empty(),
        "ZeroHopDirect must wait behind active_mesh before issuing GetContactByKey"
    );

    let mut bin = vec![ResponseCode::BinaryResponse.as_byte(), 0];
    bin.extend_from_slice(&[1; 4]);
    bin.extend_from_slice(&[0u8; 52]);
    h.deliver(bin);
    assert_eq!(h.take_finished().len(), 1);

    let sent_lookup = h.take_sent();
    assert_eq!(sent_lookup[0].1[0], CommandCode::GetContactByKey.as_byte());
    assert_eq!(&sent_lookup[0].1[1..33], &pk_b);

    let mut cf = vec![ResponseCode::Contact.as_byte()];
    cf.extend_from_slice(&pk_b);
    cf.push(ContactType::Repeater.as_byte());
    cf.push(0);
    cf.push(1);
    let mut path_buf = [0u8; 64];
    path_buf[0] = 0xAA;
    cf.extend_from_slice(&path_buf);
    let mut name_buf = [0u8; 32];
    name_buf[..4].copy_from_slice(b"RepB");
    cf.extend_from_slice(&name_buf);
    cf.extend_from_slice(&100u32.to_le_bytes());
    cf.extend_from_slice(&0i32.to_le_bytes());
    cf.extend_from_slice(&0i32.to_le_bytes());
    cf.extend_from_slice(&100u32.to_le_bytes());
    h.deliver(cf);

    let sent_zero = h.take_sent();
    assert_eq!(sent_zero[0].1[0], CommandCode::UpdateContact.as_byte());
    assert_eq!(sent_zero[0].1[35], 0);
    h.deliver(vec![ResponseCode::Ok.as_byte()]);

    let sent_anon = h.take_sent();
    assert_eq!(sent_anon[0].1[0], CommandCode::SendAnonReq.as_byte());
    h.deliver(sent_frame_route(0, [2; 4], 1_000));

    let fx_cancel = h.link.cancel(h_regions, h.clock());
    let rollback = fx_cancel
        .into_iter()
        .find_map(|e| match e {
            LinkEffect::SendFrame { bytes, .. } => Some(bytes.to_vec()),
            _ => None,
        })
        .expect("cancel during ZeroHopAttempt must roll back original out_path");
    assert_eq!(rollback[0], CommandCode::UpdateContact.as_byte());
    assert_eq!(rollback[35], 1);
    assert_eq!(rollback[36], 0xAA);
}

#[test]
fn same_discriminant_send_login_prefix_hazard_and_immediate_cancel_retry() {
    let mut h = TestHarness::new();
    let pk_a = [0xAA; 32];
    let mut pk_a_colliding = [0xAA; 32];
    pk_a_colliding[4] = 0x55;

    let _ = h.enqueue_mesh(
        1,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("guest".into()),
        },
        MeshRequestPriority::Background,
        None,
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(0, [1; 4], 930));

    let _ = h.enqueue_mesh(
        2,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("admin".into()),
        },
        MeshRequestPriority::Interactive,
        None,
    );
    assert!(h.take_finished().is_empty() && h.take_sent().is_empty());
    h.deliver(login_ok_frame([0xAA; 6], false));
    assert!(matches!(
        &h.take_finished()[..],
        [(1, Ok(CommandOutput::Login(Some(info))))] if !info.is_admin()
    ));
    assert_eq!(h.take_sent()[0].1[0], CommandCode::SendLogin.as_byte());
    h.deliver(sent_frame_route(0, [2; 4], 930));
    h.deliver(login_ok_frame([0xAA; 6], true));
    assert!(matches!(
        &h.take_finished()[..],
        [(2, Ok(CommandOutput::Login(Some(info))))] if info.is_admin()
    ));

    let h_cancel = h.enqueue_mesh(
        3,
        Command::RequestOwnerInfo { public_key: pk_a },
        MeshRequestPriority::Interactive,
        None,
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(0, [3; 4], 930));
    let c_eff = h.link.cancel(h_cancel, h.clock());
    h.record(c_eff);

    let _ = h.enqueue_mesh(
        4,
        Command::SendLogin {
            destination: pk_a_colliding,
            password: meshcore::Secret::new("admin".into()),
        },
        MeshRequestPriority::Interactive,
        None,
    );
    let s4 = h.take_sent();
    assert_eq!(
        (s4[0].1[0], &s4[0].1[1..33]),
        (CommandCode::SendLogin.as_byte(), &pk_a_colliding[..])
    );
}

#[test]
fn route_repair_rollback_on_timeout_cancel_and_ephemeral_flood_override() {
    let mut h = TestHarness::new();
    let pk = [0x77; 32];
    let saved_path = [0x11, 0x22];

    h.drive_fallback_login_to_flood(1, pk, "pw", &saved_path, [[1; 4], [2; 4], [3; 4]], 5_000);
    assert_eq!(h.retrying_via_flood, vec![1]);
    assert!(h.route_changes.is_empty());
    h.advance(15_000);
    assert_eq!(h.ack_sent()[0], CommandCode::SendLogin.as_byte());
    h.deliver(sent_frame_route(1, [9; 4], 980));
    h.advance(15_000);

    assert_eq!(h.take_finished(), vec![(1, Err(SessionError::Timeout))]);
    let rollback = h.ack_sent();
    assert_eq!(
        (rollback[0], rollback[35], &rollback[36..38]),
        (CommandCode::UpdateContact.as_byte(), 2, &saved_path[..])
    );
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert!(h.route_changes.is_empty());

    let h_ov = h.enqueue_mesh_with_repair(
        2,
        Command::SendLogin {
            destination: pk,
            password: meshcore::Secret::new("pw".into()),
        },
        MeshRequestPriority::Interactive,
        None,
        RouteRepairPolicy::FloodOverride,
    );
    let _ = h.ack_sent();
    h.deliver(contact_frame_with_path(pk, "Hilltop", 2, &saved_path));
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert!(h.route_changes.is_empty());
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(1, [4; 4], 980));

    let c_eff = h.link.cancel(h_ov, h.clock());
    h.record(c_eff);
    let rb2 = h.ack_sent();
    assert_eq!(
        (rb2[0], rb2[35], &rb2[36..38]),
        (CommandCode::UpdateContact.as_byte(), 2, &saved_path[..])
    );
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert!(h.route_changes.is_empty());

    let _ = h.enqueue_mesh_with_repair(
        3,
        Command::SendLogin {
            destination: pk,
            password: meshcore::Secret::new("pw".into()),
        },
        MeshRequestPriority::Interactive,
        None,
        RouteRepairPolicy::FloodOverride,
    );
    assert!(
        h.take_sent().is_empty(),
        "new SendLogin to same 4-byte prefix must wait for cancelled login's wire hold"
    );
    h.advance(15_000);
    let _ = h.ack_sent();
    h.deliver(contact_frame_with_path(pk, "Hilltop", 2, &saved_path));
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(1, [5; 4], 980));
    h.deliver(login_ok_frame([0x77; 6], true));
    assert!(h.take_sent().is_empty());
    assert_eq!(h.route_changes, vec![(pk, FLOOD_PATH_LEN_SENTINEL, vec![])]);
    assert!(matches!(
        &h.take_finished()[..],
        [(3, Ok(CommandOutput::Login(Some(_))))]
    ));
}

#[test]
fn factory_reset_and_reboot_surface_error_during_grace_window() {
    let mut h = TestHarness::new();
    for (owner, cmd, code) in [
        (1u64, Command::FactoryReset, ErrorCode::UnsupportedCommand),
        (2, Command::Reboot, ErrorCode::IllegalArgument),
    ] {
        let _ = h.enqueue(owner, cmd, None);
        let _ = h.ack_sent();
        h.deliver(vec![ResponseCode::Error.as_byte(), code.as_byte()]);
        assert_eq!(
            h.take_finished(),
            vec![(
                owner,
                Err(SessionError::DeviceError {
                    code: code.as_byte()
                })
            )]
        );
    }

    let _ = h.enqueue(3, Command::FactoryReset, None);
    let _ = h.ack_sent();
    h.advance(RADIO_ERASE_REBOOT_GRACE_MS - 1);
    assert!(h.take_finished().is_empty());
    h.advance(1);
    assert_eq!(h.take_finished(), vec![(3, Ok(CommandOutput::Unit))]);
}

#[test]
fn finish_mesh_cancels_queued_and_in_flight_retransmit() {
    let pk_a = [0xAA; 32];

    let mut h = TestHarness::new();
    let _ = h.enqueue_mesh(
        1,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("admin".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(0, [1; 4], 930));
    let _ = h.enqueue(2, Command::GetBattery, None);
    let _ = h.ack_sent();
    h.advance(5_000);
    assert!(h.take_sent().is_empty());
    h.deliver(login_ok_frame([0xAA; 6], true));
    assert!(matches!(
        &h.take_finished()[..],
        [(1, Ok(CommandOutput::Login(Some(info))))] if info.is_admin()
    ));
    let _ = h.enqueue_mesh(
        3,
        Command::RequestStatus { public_key: pk_a },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    h.deliver(vec![ResponseCode::Battery.as_byte(), 0xD0, 0x0F]);
    let after_bat = h.take_sent();
    assert_eq!(after_bat.len(), 1);
    assert_eq!(after_bat[0].1[0], CommandCode::SendStatusRequest.as_byte());

    let mut h2 = TestHarness::new();
    let _ = h2.enqueue_mesh(
        10,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("admin".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    let _ = h2.ack_sent();
    h2.deliver(sent_frame_route(0, [10; 4], 930));
    h2.advance(5_000);
    let retry_sent = h2.take_sent();
    assert_eq!(retry_sent[0].1[0], CommandCode::SendLogin.as_byte());
    let w2 = retry_sent[0].0;
    h2.deliver(login_ok_frame([0xAA; 6], true));
    assert_eq!(h2.link.drain_pending_cancels(), vec![w2]);
    assert!(matches!(
        &h2.take_finished()[..],
        [(10, Ok(CommandOutput::Login(Some(_))))]
    ));
    let _ = h2.enqueue_mesh(
        11,
        Command::RequestStatus { public_key: pk_a },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    assert!(h2.take_sent().is_empty());
    h2.complete_write(w2, Ok(()));
    h2.deliver(sent_frame_route(0, [12; 4], 930));
    assert_eq!(
        h2.take_sent()[0].1[0],
        CommandCode::SendStatusRequest.as_byte()
    );
}

#[test]
fn pending_write_prefix_hazard_and_unsent_inbound_guard() {
    let mut h = TestHarness::new();
    let pk_a = [0xAA; 32];
    let _ = h.enqueue_mesh(
        1,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("guest".into()),
        },
        MeshRequestPriority::Background,
        None,
    );
    let w1 = h.take_sent()[0].0;
    let _ = h.enqueue_mesh(
        2,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("admin".into()),
        },
        MeshRequestPriority::Interactive,
        None,
    );
    assert!(h.take_finished().is_empty());
    assert!(h.link.drain_pending_cancels().is_empty());
    h.deliver(login_ok_frame([0xAA; 6], false));
    assert!(h.take_finished().is_empty());
    h.complete_write(w1, Ok(()));
    h.deliver(sent_frame_route(0, [1; 4], 930));
    h.deliver(login_ok_frame([0xAA; 6], false));
    assert!(matches!(
        &h.take_finished()[..],
        [(1, Ok(CommandOutput::Login(Some(info))))] if !info.is_admin()
    ));
    assert_eq!(h.ack_sent()[0], CommandCode::SendLogin.as_byte());
    h.deliver(sent_frame_route(0, [2; 4], 930));
    h.deliver(login_ok_frame([0xAA; 6], true));
    assert!(matches!(
        &h.take_finished()[..],
        [(2, Ok(CommandOutput::Login(Some(info))))] if info.is_admin()
    ));
}

#[test]
fn flood_scope_reset_observable_confirmation_across_ok_timeout_and_unsupported() {
    let mut ok_h = TestHarness::new_unconfirmed();
    let _ = ok_h.enqueue(1, Command::SetFloodScope { scope: None }, None);
    assert_eq!(
        ok_h.ack_sent(),
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    ok_h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(ok_h.take_finished(), vec![(1, Ok(CommandOutput::Unit))]);
    let _ = ok_h.enqueue(2, dm_cmd("confirmed-baseline"), None);
    assert_eq!(ok_h.take_sent()[0].1[0], CommandCode::SendMessage.as_byte());

    let mut to_h = TestHarness::new_unconfirmed();
    let _ = to_h.enqueue(1, Command::SetFloodScope { scope: None }, None);
    assert_eq!(
        to_h.ack_sent(),
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    to_h.advance(RadioLinkConfig::default().default_timeout_ms);
    assert_eq!(to_h.take_finished(), vec![(1, Err(SessionError::Timeout))]);
    let _ = to_h.enqueue(2, dm_cmd("self-heal-after-timeout"), None);
    assert_eq!(
        to_h.ack_sent(),
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    to_h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(to_h.ack_sent()[0], CommandCode::SendMessage.as_byte());
    to_h.deliver(sent_frame_route(0, [9; 4], 500));
    let _ = to_h.take_finished();
    let _ = to_h.enqueue(3, dm_cmd("now-confirmed"), None);
    assert_eq!(to_h.take_sent()[0].1[0], CommandCode::SendMessage.as_byte());

    let mut err_h = TestHarness::new_unconfirmed();
    let _ = err_h.enqueue(1, Command::SetFloodScope { scope: None }, None);
    let _ = err_h.ack_sent();
    err_h.deliver(vec![
        ResponseCode::Error.as_byte(),
        ErrorCode::BadState.as_byte(),
    ]);
    assert!(matches!(&err_h.take_finished()[..], [(1, Err(_))]));
    let _ = err_h.enqueue(2, dm_cmd("self-heal-after-err"), None);
    assert_eq!(
        err_h.ack_sent(),
        vec![CommandCode::SetFloodScope.as_byte(), 0]
    );
    err_h.deliver(vec![ResponseCode::Disabled.as_byte()]);
    assert_eq!(err_h.ack_sent()[0], CommandCode::SendMessage.as_byte());
    err_h.deliver(sent_frame_route(0, [10; 4], 500));
    assert!(matches!(
        &err_h.take_finished()[..],
        [(2, Ok(CommandOutput::Packet(InboundPacket::MessageSent(_))))]
    ));

    for unsupported_frame in [
        vec![ResponseCode::Disabled.as_byte()],
        vec![
            ResponseCode::Error.as_byte(),
            ErrorCode::UnsupportedCommand.as_byte(),
        ],
    ] {
        let mut h = TestHarness::new_unconfirmed();
        let _ = h.enqueue(1, Command::SetFloodScope { scope: None }, None);
        let _ = h.ack_sent();
        h.deliver(unsupported_frame);
        assert!(matches!(&h.take_finished()[..], [(1, Err(_))]));

        let _ = h.enqueue(2, dm_cmd("dm-after-disabled"), None);
        assert_eq!(h.ack_sent()[0], CommandCode::SendMessage.as_byte());
        h.deliver(sent_frame_route(0, [11; 4], 500));
        assert!(matches!(
            &h.take_finished()[..],
            [(2, Ok(CommandOutput::Packet(InboundPacket::MessageSent(_))))]
        ));

        let _ = h.enqueue(3, ch_cmd(0, "hello"), None);
        assert_eq!(h.ack_sent()[0], CommandCode::SendChannelMessage.as_byte());
        h.deliver(vec![ResponseCode::Ok.as_byte()]);
        assert_eq!(h.take_finished(), vec![(3, Ok(CommandOutput::Unit))]);
    }
}

#[test]
fn login_fail_after_path_update_retains_route_and_local_timeout_cancels_pending_write() {
    let pk = [0xAB; 32];
    let p6: [u8; 6] = pk[..6].try_into().unwrap();
    let login_fail_frame = || [&[ResponseCode::LoginFailed.as_byte(), 0][..], &p6[..]].concat();
    let path_update_frame = || [&[ResponseCode::PathUpdate.as_byte()][..], &pk[..]].concat();

    let mut rb = TestHarness::new();
    rb.drive_fallback_login_to_flood(1, pk, "wrong", &[0x22], [[1; 4], [2; 4], [3; 4]], 10_000);
    rb.deliver(login_fail_frame());
    assert_eq!(rb.ack_sent()[0], CommandCode::UpdateContact.as_byte());
    rb.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(
        rb.take_finished(),
        vec![(1, Ok(CommandOutput::Login(None)))]
    );

    let mut keep = TestHarness::new();
    keep.drive_fallback_login_to_flood(2, pk, "wrong", &[0x22], [[4; 4], [5; 4], [6; 4]], 10_000);
    keep.deliver(path_update_frame());
    keep.deliver(login_fail_frame());
    assert!(keep.take_sent().is_empty());
    assert!(keep.route_changes.is_empty());
    assert_eq!(
        keep.take_finished(),
        vec![(2, Ok(CommandOutput::Login(None)))]
    );

    let mut to = TestHarness::new();
    let _ = to.enqueue(10, Command::GetTime, None);
    let w_stalled = to.take_sent()[0].0;
    to.advance(RadioLinkConfig::default().default_timeout_ms);
    assert_eq!(to.take_finished(), vec![(10, Err(SessionError::Timeout))]);
    assert_eq!(to.link.drain_pending_cancels(), vec![w_stalled]);

    let _ = to.enqueue(11, Command::GetTime, None);
    let _ = to.take_sent();
    let mut time_pkt = vec![ResponseCode::CurrentTime.as_byte()];
    time_pkt.extend_from_slice(&1234u32.to_le_bytes());
    to.deliver(time_pkt);
    assert!(matches!(
        &to.take_finished()[..],
        [(
            11,
            Ok(CommandOutput::Packet(InboundPacket::CurrentTime(1234)))
        )]
    ));
    assert!(to.link.drain_pending_cancels().is_empty());
}

#[test]
fn cancel_local_zeroizes_and_clears_then_send_secret_frame() {
    let mut h = TestHarness::new();
    let scope = FloodScopeKey::Key([0xDD; 16]);
    let _ = h.enqueue(1, ch_cmd(0, "prime-scope"), Some(scope));
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let _ = h.take_finished();

    let secret_pw = "secret-admin-pw";
    let handle = h.enqueue_mesh(
        2,
        Command::SendLogin {
            destination: [0x55; 32],
            password: meshcore::Secret::new(secret_pw.into()),
        },
        MeshRequestPriority::Interactive,
        None,
    );
    let set_scope = h.ack_sent();
    assert_eq!(set_scope, vec![CommandCode::SetFloodScope.as_byte(), 0]);

    let has_secret_before = match &h.link.active_local.as_ref().unwrap().expect {
        super::Expect::ApplyFloodScopeThenSend { next_frame, .. } => next_frame
            .windows(secret_pw.len())
            .any(|w| w == secret_pw.as_bytes()),
        _ => false,
    };
    assert!(
        has_secret_before,
        "witness: ApplyFloodScopeThenSend holds secret next_frame before cancel"
    );

    let eff = h.link.cancel(handle, h.clock());
    h.record(eff);

    match &h.link.active_local.as_ref().unwrap().expect {
        super::Expect::ApplyFloodScopeThenSend { next_frame, .. } => {
            assert!(next_frame.is_empty());
            assert!(
                !next_frame
                    .windows(secret_pw.len())
                    .any(|w| w == secret_pw.as_bytes())
            );
        }
        other => panic!("expected detached ApplyFloodScopeThenSend, got {other:?}"),
    }
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert!(h.take_sent().is_empty());
}

fn wire_send_text_ts_and_attempt(frame: &[u8]) -> (u32, u8) {
    assert_eq!(frame[0], CommandCode::SendMessage.as_byte());
    (
        u32::from_le_bytes(frame[3..7].try_into().unwrap()),
        frame[2],
    )
}

#[test]
fn outbound_room_peer_encoder_advances_room_clock_across_login_post_and_cli() {
    let mut h = TestHarness::new();
    let room_pk = [0x31; 32];
    let room_p6 = [0x31; 6];
    let post_1 = [0xA1; 16];
    let post_2 = [0xA2; 16];

    let _ = h.enqueue_mesh(
        1,
        Command::SendLogin {
            destination: room_pk,
            password: meshcore::Secret::new("admin".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Room),
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame([0x31; 4], 500));
    h.deliver(login_ok_frame(room_p6, true));
    let _ = h.take_finished();
    let after_login = h.link.room_wire_clocks.get(&room_pk).copied().unwrap();
    assert_eq!(after_login.last_wire_ts, BASE_UNIX);

    let _ = h.enqueue_with_room_peer(
        2,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("post 1".into()),
            timestamp_secs: BASE_UNIX,
            text_type: TextType::PlainText,
            attempt: 0,
        },
        None,
        Some(OutboundRoomPeer::Post {
            public_key: room_pk,
            message_id: post_1,
            is_retry: false,
        }),
    );
    let frame_1 = h.ack_sent();
    let (ts_1, attempt_1) = wire_send_text_ts_and_attempt(&frame_1);
    assert_eq!(ts_1, BASE_UNIX + 1);
    assert_eq!(attempt_1, 0);
    h.deliver(sent_frame([1; 4], 500));
    let _ = h.take_finished();

    let _ = h.enqueue_with_room_peer(
        3,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("post 1".into()),
            timestamp_secs: BASE_UNIX,
            text_type: TextType::PlainText,
            attempt: 1,
        },
        None,
        Some(OutboundRoomPeer::Post {
            public_key: room_pk,
            message_id: post_1,
            is_retry: true,
        }),
    );
    let frame_1_retry = h.ack_sent();
    let (ts_1_retry, attempt_1_retry) = wire_send_text_ts_and_attempt(&frame_1_retry);
    assert_eq!(ts_1_retry, ts_1);
    assert_eq!(attempt_1_retry, 1);
    h.deliver(sent_frame([2; 4], 500));
    let _ = h.take_finished();

    let _ = h.enqueue_with_room_peer(
        4,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("01|get name".into()),
            timestamp_secs: BASE_UNIX,
            text_type: TextType::CliData,
            attempt: 0,
        },
        None,
        Some(OutboundRoomPeer::Cli {
            public_key: room_pk,
        }),
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame([0; 4], 500));
    let _ = h.take_finished();
    let after_cli = h.link.room_wire_clocks.get(&room_pk).copied().unwrap();
    assert_eq!(after_cli.last_wire_ts, BASE_UNIX + 1);

    let _ = h.enqueue_with_room_peer(
        5,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("post 1".into()),
            timestamp_secs: BASE_UNIX,
            text_type: TextType::PlainText,
            attempt: 5,
        },
        None,
        Some(OutboundRoomPeer::Post {
            public_key: room_pk,
            message_id: post_1,
            is_retry: true,
        }),
    );
    let frame_after_cli = h.ack_sent();
    let (ts_after_cli, attempt_after_cli) = wire_send_text_ts_and_attempt(&frame_after_cli);
    assert!(ts_after_cli > after_cli.last_wire_ts);
    assert_eq!(attempt_after_cli, 0);
    h.deliver(sent_frame([3; 4], 500));
    let _ = h.take_finished();

    let _ = h.enqueue_with_room_peer(
        6,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("post 2".into()),
            timestamp_secs: BASE_UNIX,
            text_type: TextType::PlainText,
            attempt: 0,
        },
        None,
        Some(OutboundRoomPeer::Post {
            public_key: room_pk,
            message_id: post_2,
            is_retry: false,
        }),
    );
    let frame_2 = h.ack_sent();
    let (ts_2, attempt_2) = wire_send_text_ts_and_attempt(&frame_2);
    assert!(ts_2 > ts_after_cli);
    assert_eq!(attempt_2, 0);
}

#[test]
fn repeater_and_sensor_cli_and_login_do_not_advance_room_wire_clocks() {
    let mut h = TestHarness::new();
    let room_pk = [0x41; 32];
    let room_p6 = [0x41; 6];
    let rep_pk = [0x42; 32];
    let rep_p6 = [0x42; 6];
    let sensor_pk = [0x43; 32];
    let sensor_p6 = [0x43; 6];
    let post_1 = [0xB1; 16];

    h.unix_secs = BASE_UNIX + 10;
    h.now_ms = 10_000;
    let _ = h.enqueue_with_room_peer(
        1,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("room post".into()),
            timestamp_secs: BASE_UNIX + 10,
            text_type: TextType::PlainText,
            attempt: 0,
        },
        None,
        Some(OutboundRoomPeer::Post {
            public_key: room_pk,
            message_id: post_1,
            is_retry: false,
        }),
    );
    let frame_1 = h.ack_sent();
    let (ts_1, _) = wire_send_text_ts_and_attempt(&frame_1);
    assert_eq!(ts_1, BASE_UNIX + 10);
    h.deliver(sent_frame([1; 4], 500));
    let _ = h.take_finished();

    h.unix_secs = BASE_UNIX + 50;
    h.now_ms = 50_000;
    for (owner, peer_pk, peer_p6, ct) in [
        (2u64, rep_pk, rep_p6, ContactType::Repeater),
        (4u64, sensor_pk, sensor_p6, ContactType::Sensor),
    ] {
        let _ = h.enqueue_mesh(
            owner,
            Command::SendLogin {
                destination: peer_pk,
                password: meshcore::Secret::new("admin".into()),
            },
            MeshRequestPriority::Interactive,
            Some(ct),
        );
        let _ = h.ack_sent();
        h.deliver(sent_frame([peer_p6[0]; 4], 500));
        h.deliver(login_ok_frame(peer_p6, true));
        let _ = h.take_finished();

        let _ = h.enqueue(
            owner + 1,
            Command::SendText {
                destination_prefix: peer_p6,
                text: meshcore::Secret::new("01|get name".into()),
                timestamp_secs: BASE_UNIX + 50,
                text_type: TextType::CliData,
                attempt: 0,
            },
            None,
        );
        let _ = h.ack_sent();
        h.deliver(sent_frame([0; 4], 500));
        let _ = h.take_finished();
    }

    assert!(!h.link.room_wire_clocks.contains_key(&rep_pk));
    assert!(!h.link.room_wire_clocks.contains_key(&sensor_pk));
    assert_eq!(
        h.link
            .room_wire_clocks
            .get(&room_pk)
            .map(|c| c.last_wire_ts),
        Some(BASE_UNIX + 10)
    );

    let _ = h.enqueue_with_room_peer(
        6,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("room post".into()),
            timestamp_secs: BASE_UNIX + 10,
            text_type: TextType::PlainText,
            attempt: 5,
        },
        None,
        Some(OutboundRoomPeer::Post {
            public_key: room_pk,
            message_id: post_1,
            is_retry: true,
        }),
    );
    let frame_retry_after_non_room_cli = h.ack_sent();
    let (ts_retry_1, attempt_retry_1) =
        wire_send_text_ts_and_attempt(&frame_retry_after_non_room_cli);
    assert_eq!(ts_retry_1, BASE_UNIX + 10);
    assert_eq!(attempt_retry_1, 5);
    h.deliver(sent_frame([2; 4], 500));
    let _ = h.take_finished();

    let _ = h.enqueue_with_room_peer(
        7,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("02|get name".into()),
            timestamp_secs: BASE_UNIX + 50,
            text_type: TextType::CliData,
            attempt: 0,
        },
        None,
        Some(OutboundRoomPeer::Cli {
            public_key: room_pk,
        }),
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame([0; 4], 500));
    let _ = h.take_finished();
    let room_clock_after_room_cli = h
        .link
        .room_wire_clocks
        .get(&room_pk)
        .map(|c| c.last_wire_ts)
        .unwrap();
    assert!(room_clock_after_room_cli >= BASE_UNIX + 50);

    let _ = h.enqueue_with_room_peer(
        8,
        Command::SendText {
            destination_prefix: room_p6,
            text: meshcore::Secret::new("room post".into()),
            timestamp_secs: BASE_UNIX + 10,
            text_type: TextType::PlainText,
            attempt: 5,
        },
        None,
        Some(OutboundRoomPeer::Post {
            public_key: room_pk,
            message_id: post_1,
            is_retry: true,
        }),
    );
    let frame_retry_after_room_cli = h.ack_sent();
    let (ts_retry_2, attempt_retry_2) = wire_send_text_ts_and_attempt(&frame_retry_after_room_cli);
    assert!(ts_retry_2 > room_clock_after_room_cli);
    assert_eq!(attempt_retry_2, 0);
}

#[test]
fn untagged_wire_hold_absorbs_stale_replies_and_tracks_40s_unconsumed_login() {
    let mut h = TestHarness::new();
    let pk_a = [0xAA; 32];
    let pk_b = [0xBB; 32];
    let pk_c = [0xCC; 32];
    let pk_d = [0xDD; 32];

    let h1 = h.enqueue_mesh(
        1,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("pw-good".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(0, [1; 4], 1_000));
    h.now_ms += 100;
    let c_eff = h.link.cancel(h1, h.clock());
    h.record(c_eff);

    assert_eq!(h.link.next_deadline(), Some(MonotonicMillis(5_000)));
    assert!(
        h.link
            .has_ambiguous_unconsumed_login(pk_a, "pw-bad", MonotonicMillis(h.now_ms))
    );
    assert!(
        !h.link
            .has_ambiguous_unconsumed_login(pk_a, "pw-good", MonotonicMillis(h.now_ms))
    );

    let _ = h.enqueue_mesh(
        2,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("pw-bad".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    assert!(h.take_sent().is_empty());

    let _ = h.enqueue_mesh(
        3,
        Command::RequestOwnerInfo { public_key: pk_b },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    assert_eq!(h.ack_sent()[0], CommandCode::BinaryRequest.as_byte());
    h.deliver(sent_frame_route(0, [3; 4], 1_000));
    h.deliver(binary_resp([3; 4], b"1.9\nPeerB\nOps"));
    assert!(matches!(
        &h.take_finished()[..],
        [(3, Ok(CommandOutput::OwnerInfo(_)))]
    ));
    assert!(h.take_sent().is_empty());

    h.deliver(login_ok_frame([0xAA; 6], true));
    assert!(h.take_finished().is_empty());
    assert_eq!(h.ack_sent()[0], CommandCode::SendLogin.as_byte());
    h.deliver(sent_frame_route(0, [2; 4], 1_000));
    h.deliver(login_ok_frame([0xAA; 6], false));
    assert!(matches!(
        &h.take_finished()[..],
        [(2, Ok(CommandOutput::Login(Some(info))))] if !info.is_admin()
    ));

    let h4 = h.enqueue_mesh(
        4,
        Command::RequestStatus { public_key: pk_c },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(0, [4; 4], 1_000));
    let c4 = h.link.cancel(h4, h.clock());
    h.record(c4);

    let _ = h.enqueue_mesh(
        5,
        Command::RequestStatus { public_key: pk_c },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    assert!(h.take_sent().is_empty());
    h.advance(2_999);
    assert!(h.take_sent().is_empty());
    h.advance(1);
    assert_eq!(h.ack_sent()[0], CommandCode::SendStatusRequest.as_byte());
    h.deliver(sent_frame_route(0, [5; 4], 1_000));
    h.deliver(status_frame([0xCC; 6], &[0u8; 48]));
    assert!(matches!(
        &h.take_finished()[..],
        [(5, Ok(CommandOutput::Status(_)))]
    ));

    let _ = h.enqueue_mesh(
        6,
        Command::SendLogin {
            destination: pk_d,
            password: meshcore::Secret::new("valid-pw".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
    );
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(0, [6; 4], 1_000));
    h.advance(5_000);
    let _ = h.ack_sent();
    let last_tx_ms = h.now_ms;
    h.deliver(sent_frame_route(0, [7; 4], 1_000));
    h.advance(5_000);
    assert_eq!(h.take_finished(), vec![(6, Err(SessionError::Timeout))]);
    assert!(h.link.has_ambiguous_unconsumed_login(
        pk_d,
        "wrong-pw",
        MonotonicMillis(last_tx_ms + 39_999)
    ));
    assert!(!h.link.has_ambiguous_unconsumed_login(
        pk_d,
        "valid-pw",
        MonotonicMillis(last_tx_ms + 39_999)
    ));
    assert!(!h.link.has_ambiguous_unconsumed_login(
        pk_d,
        "wrong-pw",
        MonotonicMillis(last_tx_ms + 40_000)
    ));
}

#[test]
fn pending_route_restore_effects_track_clobber_rollback_path_update_and_flood_success() {
    let pk_a = [0x61; 32];
    let pk_b = [0x62; 32];
    let pk_c = [0x63; 32];
    let saved_path = [0x11, 0x22];

    let mut h = TestHarness::new();
    let _ = h.enqueue_mesh_with_repair(
        1,
        Command::SendLogin {
            destination: pk_a,
            password: meshcore::Secret::new("pw".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
        RouteRepairPolicy::FloodOverride,
    );
    assert_eq!(h.ack_sent()[0], CommandCode::GetContactByKey.as_byte());
    let contact_bytes = contact_frame_with_path(pk_a, "RepA", 2, &saved_path);
    let raw_effects = h.link.handle_inbound_frame(&contact_bytes, h.clock());
    let save_idx = raw_effects
        .iter()
        .position(|e| {
            matches!(
                e,
                LinkEffect::SavePendingRouteRestore {
                    public_key,
                    out_path_length: 2,
                    out_path,
                } if *public_key == pk_a && out_path.as_slice() == saved_path
            )
        })
        .expect("SavePendingRouteRestore must be emitted");
    let reset_idx = raw_effects
        .iter()
        .position(|e| matches!(e, LinkEffect::SendFrame { bytes, .. } if bytes[0] == CommandCode::ResetPath.as_byte()))
        .expect("ResetPath SendFrame must be emitted");
    assert!(save_idx < reset_idx);
    h.record(raw_effects);

    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(1, [1; 4], 980));
    h.advance(15_000);
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(1, [2; 4], 980));
    h.advance(15_000);
    assert_eq!(h.take_finished(), vec![(1, Err(SessionError::Timeout))]);
    assert!(h.cleared_route_restores.is_empty());
    assert_eq!(h.ack_sent()[0], CommandCode::UpdateContact.as_byte());
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert_eq!(h.cleared_route_restores, vec![pk_a]);

    h.saved_route_restores.clear();
    h.cleared_route_restores.clear();
    let _ = h.enqueue_mesh_with_repair(
        2,
        Command::SendLogin {
            destination: pk_b,
            password: meshcore::Secret::new("pw".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
        RouteRepairPolicy::FloodOverride,
    );
    let _ = h.ack_sent();
    h.deliver(contact_frame_with_path(pk_b, "RepB", 2, &saved_path));
    assert_eq!(h.saved_route_restores, vec![(pk_b, 2, saved_path.to_vec())]);
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(1, [3; 4], 980));
    let path_update = [&[ResponseCode::PathUpdate.as_byte()][..], &pk_b[..]].concat();
    h.deliver(path_update);
    assert_eq!(h.cleared_route_restores, vec![pk_b]);
    h.deliver(login_ok_frame([0x62; 6], true));
    assert_eq!(h.cleared_route_restores, vec![pk_b]);
    let _ = h.take_finished();

    h.saved_route_restores.clear();
    h.cleared_route_restores.clear();
    let _ = h.enqueue_mesh_with_repair(
        3,
        Command::SendLogin {
            destination: pk_c,
            password: meshcore::Secret::new("pw".into()),
        },
        MeshRequestPriority::Interactive,
        Some(ContactType::Repeater),
        RouteRepairPolicy::FloodOverride,
    );
    let _ = h.ack_sent();
    h.deliver(contact_frame_with_path(pk_c, "RepC", 2, &saved_path));
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let _ = h.ack_sent();
    h.deliver(sent_frame_route(1, [4; 4], 980));
    h.deliver(login_ok_frame([0x63; 6], true));
    assert_eq!(h.cleared_route_restores, vec![pk_c]);
    assert_eq!(
        h.route_changes,
        vec![(pk_c, FLOOD_PATH_LEN_SENTINEL, Vec::new())]
    );
}

#[test]
fn is_handle_dispatched_and_auto_fetch_disable_and_clkreboot() {
    let mut h = TestHarness::new();
    let scope = FloodScopeKey::Key([0xEE; 16]);
    let _ = h.enqueue(1, ch_cmd(0, "prime"), Some(scope));
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let _ = h.ack_sent();
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    let _ = h.take_finished();

    let dm_handle = h.enqueue(2, dm_cmd("after-scope"), None);
    assert!(!h.link.is_handle_dispatched(dm_handle));
    assert_eq!(h.ack_sent(), vec![CommandCode::SetFloodScope.as_byte(), 0]);
    h.deliver(vec![ResponseCode::Ok.as_byte()]);
    assert!(h.link.is_handle_dispatched(dm_handle));
    assert_eq!(h.ack_sent()[0], CommandCode::SendMessage.as_byte());
    h.deliver(sent_frame([1; 4], 500));
    let _ = h.take_finished();

    let _ = h.link.set_auto_fetch(true, MonotonicMillis(h.now_ms));
    let _ = h.enqueue(3, Command::GetTime, None);
    assert_eq!(h.ack_sent()[0], CommandCode::GetTime.as_byte());
    h.deliver(vec![ResponseCode::MessagesWaiting.as_byte()]);
    assert!(h.take_sent().is_empty());
    let _ = h.link.set_auto_fetch(false, MonotonicMillis(h.now_ms));
    let mut time_pkt = vec![ResponseCode::CurrentTime.as_byte()];
    time_pkt.extend_from_slice(&BASE_UNIX.to_le_bytes());
    h.deliver(time_pkt);
    assert!(h.take_sent().is_empty());
    let _ = h.take_finished();

    let _ = h.link.set_auto_fetch(true, MonotonicMillis(h.now_ms));
    h.deliver(vec![ResponseCode::MessagesWaiting.as_byte()]);
    assert_eq!(h.ack_sent(), vec![CommandCode::GetMessage.as_byte()]);
    let _ = h.link.set_auto_fetch(false, MonotonicMillis(h.now_ms));
    let mut msg = vec![ResponseCode::ContactMessageReceived.as_byte()];
    msg.extend_from_slice(&[0x33; 6]);
    msg.push(1);
    msg.push(TextType::PlainText.as_byte());
    msg.extend_from_slice(&BASE_UNIX.to_le_bytes());
    msg.extend_from_slice(b"in-flight");
    let raw_eff = h.link.handle_inbound_frame(&msg, h.clock());
    assert!(raw_eff.iter().any(|e| matches!(
        e,
        LinkEffect::InboundPacket(InboundPacket::ContactMessageReceived(m)) if m.text == "in-flight"
    )));
    h.record(raw_eff);
    assert!(h.take_sent().is_empty());

    assert!(super::is_reboot_cli_verb("clkreboot"));
    assert!(super::is_reboot_cli_verb("0A|clkreboot"));
    let _ = h.enqueue(
        4,
        Command::RunCli {
            command: meshcore::Secret::new("clkreboot".into()),
        },
        None,
    );
    let sent_cli = h.ack_sent();
    assert_eq!(sent_cli[0], CommandCode::RunCliCommand.as_byte());
    assert_eq!(&sent_cli[1..], b"clkreboot");
    h.advance(RADIO_ERASE_REBOOT_GRACE_MS);
    assert_eq!(h.take_finished(), vec![(4, Ok(CommandOutput::Unit))]);
}
