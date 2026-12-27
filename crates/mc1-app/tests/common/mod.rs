#[path = "../../../meshcore/tests/common/frames.rs"]
pub mod frames;

#[allow(unused_imports)]
pub use frames::{
    DeviceInfoSpec, FrameBuilder, SelfInfoSpec, ack_frame, channel_data_frame, contact_frame,
    contact_message_frame, contacts_end_frame, contacts_start_frame, current_time_frame,
    disabled_frame, message_sent_frame, no_more_messages_frame, ok_frame,
};

use std::collections::VecDeque;
use std::sync::Arc;

use mc1_app::{
    AppEngine, ConnectionPhase, EngineClock, EngineEffect, EngineInput, SecretString, StepError,
    TransportDirective, WriteId, WriteOutcome,
};
use mc1_codecs::{DeviceId, LinkGeneration, MonotonicMillis, PublicKey, RadioId, UnixSeconds};
use mc1_store::backup::dto::ConnectionMethodDto;
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use meshcore::{
    CommandCode, ContactFlags, ContactType, ErrorCode, MeshContact, ResponseCode, TextType,
};

pub const BASE_UNIX: u32 = 1_750_000_000;

#[allow(dead_code)]
pub const TEST_CLIENT_PRV: [u8; 64] = [
    0x70, 0x65, 0xe1, 0x8f, 0xd9, 0xfa, 0xbb, 0x70, 0xc1, 0xed, 0x90, 0xdc, 0xa1, 0x99, 0x07, 0xde,
    0x69, 0x8c, 0x88, 0xb7, 0x09, 0xea, 0x14, 0x6e, 0xaf, 0xd9, 0x3d, 0x9b, 0x83, 0x0c, 0x7b, 0x60,
    0xc4, 0x68, 0x11, 0x93, 0xc7, 0x9b, 0xbc, 0x39, 0x94, 0x5b, 0xa8, 0x06, 0x41, 0x04, 0xbb, 0x61,
    0x8f, 0x8f, 0xd7, 0xa8, 0x4a, 0x0a, 0xf6, 0xf5, 0x70, 0x33, 0xd6, 0xe8, 0xdd, 0xcd, 0x64, 0x71,
];

#[allow(dead_code)]
pub const TEST_CLIENT_PUB: [u8; 32] = [
    0x1e, 0xc7, 0x71, 0x75, 0xb0, 0x91, 0x8e, 0xd2, 0x06, 0xf9, 0xae, 0x04, 0xec, 0x13, 0x6d, 0x6d,
    0x5d, 0x43, 0x15, 0xbb, 0x26, 0x30, 0x54, 0x27, 0xf6, 0x45, 0xb4, 0x92, 0xe9, 0x35, 0x0c, 0x10,
];

#[allow(dead_code)]
pub fn clk(ms: u64, unix_delta: u32) -> EngineClock {
    EngineClock {
        monotonic: MonotonicMillis(ms),
        unix: UnixSeconds(BASE_UNIX + unix_delta),
    }
}

#[allow(dead_code)]
pub fn uuid(n: u8) -> UuidBytes {
    let mut b = [0u8; 16];
    b[15] = n;
    b
}

#[allow(dead_code)]
pub fn pk(seed: u8) -> [u8; 32] {
    let mut k = [seed; 32];
    k[0] = seed;
    k[1] = seed.wrapping_add(1);
    k
}

#[allow(dead_code)]
pub fn device_info_frame(fw: u8, max_contacts: u16, max_channels: u8, ver: &str) -> Vec<u8> {
    let tail: &[u8] = if fw >= 10 {
        &[0, 0]
    } else if fw >= 9 {
        &[0]
    } else {
        &[]
    };
    DeviceInfoSpec {
        ble_pin: 0,
        build_date: "2026",
        model: "Test",
        version: ver,
        tail,
        ..FrameBuilder::device_info(fw, max_contacts, max_channels)
    }
    .build()
}

#[allow(dead_code)]
pub fn self_info_frame(public_key: [u8; 32], name: &str) -> Vec<u8> {
    SelfInfoSpec {
        sf: 11,
        ..FrameBuilder::self_info(public_key, name)
    }
    .build()
}

#[allow(dead_code)]
pub fn channel_info_frame(idx: u8, name: &str, secret: [u8; 16]) -> Vec<u8> {
    frames::channel_info_frame(idx, name, &secret)
}

#[allow(dead_code)]
pub fn contact_msg_frame_typed(
    sender_prefix: [u8; 6],
    text_type: TextType,
    timestamp: u32,
    text: &str,
) -> Vec<u8> {
    contact_message_frame(sender_prefix, 0, text_type.as_byte(), timestamp, None, text)
}

#[allow(dead_code)]
pub fn contact_msg_frame(sender_prefix: [u8; 6], timestamp: u32, text: &str) -> Vec<u8> {
    contact_msg_frame_typed(sender_prefix, TextType::PlainText, timestamp, text)
}

#[allow(dead_code)]
pub fn sent_frame(is_flood: u8, ack: [u8; 4], est_timeout_ms: u32) -> Vec<u8> {
    message_sent_frame(is_flood, ack, est_timeout_ms)
}

#[allow(dead_code)]
pub fn send_confirmed_frame(ack: [u8; 4], rtt_ms: u32) -> Vec<u8> {
    ack_frame(ack, Some(rtt_ms))
}

#[allow(dead_code)]
pub fn err_frame(code: ErrorCode) -> Vec<u8> {
    frames::err_frame(code.as_byte())
}

#[allow(dead_code)]
pub fn login_ok_frame(prefix: [u8; 6]) -> Vec<u8> {
    let mut f = vec![ResponseCode::LoginSuccess.as_byte(), 1];
    f.extend_from_slice(&prefix);
    f
}

#[allow(dead_code)]
pub fn send_frames(fx: &[EngineEffect]) -> Vec<(LinkGeneration, WriteId, Vec<u8>)> {
    fx.iter()
        .filter_map(|e| match e {
            EngineEffect::Transport(TransportDirective::SendFrame {
                generation,
                write_id,
                bytes,
            }) => Some((*generation, *write_id, bytes.to_vec())),
            _ => None,
        })
        .collect()
}

#[allow(dead_code)]
pub fn ack_all_writes(
    engine: &mut AppEngine,
    fx: &[EngineEffect],
    clock: EngineClock,
) -> Vec<EngineEffect> {
    let mut out = Vec::new();
    for (generation, write_id, _) in send_frames(fx) {
        out.extend(write_completed(
            engine,
            generation,
            write_id,
            WriteOutcome::Acked,
            clock,
        ));
    }
    out
}

#[allow(dead_code)]
pub fn rx(
    engine: &mut AppEngine,
    generation: LinkGeneration,
    bytes: Vec<u8>,
    clock: EngineClock,
) -> Vec<EngineEffect> {
    let fx = engine
        .step(EngineInput::InboundFrame { generation, bytes }, clock)
        .unwrap();
    let _ = ack_all_writes(engine, &fx, clock);
    fx
}

#[allow(dead_code)]
pub fn connect_bt(engine: &mut AppEngine, name: &str, clock: EngineClock) -> Vec<EngineEffect> {
    let fx = engine
        .step(
            EngineInput::TransportConnected {
                transport_id: DeviceId(uuid(1)),
                connection_method: Some(ConnectionMethodDto::Bluetooth {
                    display_name: Some(name.into()),
                    peripheral_uuid: uuid(1),
                }),
                utc_offset_secs: None,
                force_full_sync: false,
            },
            clock,
        )
        .unwrap();
    let _ = ack_all_writes(engine, &fx, clock);
    fx
}

#[allow(dead_code)]
pub fn begin_factory_reset(
    engine: &mut AppEngine,
    radio_id: RadioId,
    clock: EngineClock,
) -> Vec<EngineEffect> {
    engine
        .step(
            EngineInput::BeginRadioErase {
                device_id: DeviceId(uuid(1)),
                radio_id,
                is_factory_reset: true,
            },
            clock,
        )
        .unwrap()
}

#[allow(dead_code)]
pub fn enqueue_dm(
    engine: &mut AppEngine,
    message_id: UuidBytes,
    contact_id: UuidBytes,
    text: &str,
    clock: EngineClock,
) -> Result<Vec<EngineEffect>, StepError> {
    engine.step(
        EngineInput::EnqueueDirectMessage {
            message_id,
            contact_id,
            text: text.into(),
            text_type: TextType::PlainText.as_byte(),
            reply_to_id: None,
            is_resend: false,
            is_single_attempt: false,
        },
        clock,
    )
}

#[allow(dead_code)]
pub fn write_completed(
    engine: &mut AppEngine,
    generation: LinkGeneration,
    write_id: WriteId,
    outcome: WriteOutcome,
    clock: EngineClock,
) -> Vec<EngineEffect> {
    engine
        .step(
            EngineInput::WriteCompleted {
                generation,
                write_id,
                outcome,
            },
            clock,
        )
        .unwrap()
}

#[allow(dead_code)]
pub fn contact_id_for(store: &SqliteStore, rid: RadioId, key: &[u8; 32]) -> UuidBytes {
    store
        .fetch_contact_without_avatar_by_public_key(rid.0, key)
        .unwrap()
        .unwrap()
        .id
}

#[allow(dead_code)]
pub fn has_remove_pairing(fx: &[EngineEffect], target: Option<RadioId>) -> bool {
    fx.iter().any(|e| match e {
        EngineEffect::Transport(TransportDirective::RemovePairing { radio_id, .. }) => {
            target.is_none_or(|rid| *radio_id == rid)
        }
        _ => false,
    })
}

#[allow(dead_code)]
pub struct ReadySpec<'a> {
    pub fw: u8,
    pub max_contacts: u16,
    pub ver: &'static str,
    pub self_pk: [u8; 32],
    pub name: &'a str,
    pub contacts: &'a [MeshContact],
    pub channels: &'a [(u8, &'a str, [u8; 16])],
    pub flood_scope_disabled: bool,
    pub t0_ms: u64,
    pub unix_delta: u32,
}

impl<'a> ReadySpec<'a> {
    #[allow(dead_code)]
    pub fn standard(self_pk: [u8; 32], name: &'a str, contacts: &'a [MeshContact]) -> Self {
        Self {
            fw: 14,
            max_contacts: 100,
            ver: "v1.19.0",
            self_pk,
            name,
            contacts,
            channels: &[(0, "Public", [0x11; 16])],
            flood_scope_disabled: false,
            t0_ms: 0,
            unix_delta: 0,
        }
    }
}

#[allow(dead_code)]
pub fn drive_sync_to_ready(
    engine: &mut AppEngine,
    g: LinkGeneration,
    initial_fx: Vec<EngineEffect>,
    contacts: &[MeshContact],
    channels: &[(u8, &str, [u8; 16])],
    mut step_ms: u64,
    unix_delta: u32,
) -> Vec<EngineEffect> {
    let mut pending_cmds = VecDeque::from(send_frames(&initial_fx));
    let mut all_fx = initial_fx;
    let mut safety = 0;
    while !engine
        .active()
        .is_some_and(|a| a.phase() == ConnectionPhase::Ready)
    {
        safety += 1;
        assert!(safety < 32, "handshake/sync did not reach Ready");
        let cmd = pending_cmds.pop_front().expect("pending sync command").2;
        let code = CommandCode::from_byte(cmd[0]).unwrap();
        let next_fx = match code {
            CommandCode::GetTime => rx(
                engine,
                g,
                current_time_frame(BASE_UNIX + unix_delta),
                clk(step_ms, unix_delta),
            ),
            CommandCode::GetAutoAddConfig => rx(
                engine,
                g,
                vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0],
                clk(step_ms, unix_delta),
            ),
            CommandCode::ExportPrivateKey => {
                rx(engine, g, disabled_frame(), clk(step_ms, unix_delta))
            }
            CommandCode::GetContacts => {
                let _ = rx(
                    engine,
                    g,
                    contacts_start_frame(contacts.len() as u32),
                    clk(step_ms, unix_delta),
                );
                for c in contacts {
                    let _ = rx(engine, g, contact_frame(c), clk(step_ms + 1, unix_delta));
                }
                rx(
                    engine,
                    g,
                    contacts_end_frame(Some(BASE_UNIX + unix_delta)),
                    clk(step_ms + 2, unix_delta),
                )
            }
            CommandCode::GetChannel => {
                let idx = cmd[1];
                let frame = channels
                    .iter()
                    .find(|(i, _, _)| *i == idx)
                    .map(|(i, n, s)| channel_info_frame(*i, n, *s))
                    .unwrap_or_else(|| channel_info_frame(idx, "", [0; 16]));
                rx(engine, g, frame, clk(step_ms, unix_delta))
            }
            CommandCode::GetMessage => rx(
                engine,
                g,
                no_more_messages_frame(),
                clk(step_ms, unix_delta),
            ),
            other => panic!("unexpected sync command {other:?}"),
        };
        pending_cmds.extend(send_frames(&next_fx));
        all_fx.extend(next_fx);
        step_ms += 10;
    }

    if pending_cmds
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::GetTime.as_byte()))
    {
        all_fx.extend(rx(
            engine,
            g,
            current_time_frame(BASE_UNIX + unix_delta),
            clk(step_ms, unix_delta),
        ));
    }
    all_fx
}

#[allow(dead_code)]
pub fn drive_to_ready(
    engine: &mut AppEngine,
    spec: ReadySpec<'_>,
) -> (LinkGeneration, Vec<EngineEffect>) {
    let (t0, u0) = (spec.t0_ms, spec.unix_delta);
    let fx0 = connect_bt(engine, spec.name, clk(t0, u0));
    let g = send_frames(&fx0)[0].0;
    let max_channels = u8::try_from(spec.channels.len()).unwrap();
    let _ = rx(
        engine,
        g,
        device_info_frame(spec.fw, spec.max_contacts, max_channels, spec.ver),
        clk(t0 + 10, u0),
    );
    let fx_start = rx(
        engine,
        g,
        self_info_frame(spec.self_pk, spec.name),
        clk(t0 + 20, u0),
    );
    let post_start = if send_frames(&fx_start)
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
    {
        let reply = if spec.flood_scope_disabled {
            disabled_frame()
        } else {
            ok_frame()
        };
        rx(engine, g, reply, clk(t0 + 25, u0))
    } else {
        fx_start
    };
    let all_fx = drive_sync_to_ready(
        engine,
        g,
        post_start,
        spec.contacts,
        spec.channels,
        t0 + 30,
        u0,
    );
    (g, all_fx)
}

#[allow(dead_code, clippy::too_many_arguments)]
pub fn drive_to_get_contacts(
    engine: &mut AppEngine,
    transport_id: DeviceId,
    fw: u8,
    max_contacts: u16,
    max_channels: u8,
    ver: &str,
    self_pk: [u8; 32],
    name: &str,
    force_full_sync: bool,
    t0: u64,
    u0: u32,
) -> (LinkGeneration, Vec<u8>) {
    let fx0 = engine
        .step(
            EngineInput::TransportConnected {
                transport_id,
                connection_method: None,
                utc_offset_secs: None,
                force_full_sync,
            },
            clk(t0, u0),
        )
        .unwrap();
    let g = send_frames(&fx0)[0].0;
    let _ = ack_all_writes(engine, &fx0, clk(t0 + 1, u0));
    let _ = rx(
        engine,
        g,
        device_info_frame(fw, max_contacts, max_channels, ver),
        clk(t0 + 5, u0),
    );
    let fx_si = rx(engine, g, self_info_frame(self_pk, name), clk(t0 + 10, u0));
    if send_frames(&fx_si)
        .iter()
        .any(|(_, _, b)| b.first() == Some(&CommandCode::SetFloodScope.as_byte()))
    {
        let _ = rx(engine, g, ok_frame(), clk(t0 + 13, u0));
    }
    let _ = rx(
        engine,
        g,
        current_time_frame(BASE_UNIX + u0),
        clk(t0 + 16, u0),
    );
    let _ = rx(
        engine,
        g,
        vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0],
        clk(t0 + 18, u0),
    );
    let fx_ek = rx(engine, g, disabled_frame(), clk(t0 + 20, u0));
    (g, send_frames(&fx_ek)[0].2.clone())
}

#[allow(dead_code)]
pub fn open_ready_engine(
    fw: u8,
    ver: &'static str,
    self_pk: [u8; 32],
    name: &str,
    contacts: &[MeshContact],
) -> (
    tempfile::TempDir,
    Arc<SqliteStore>,
    AppEngine,
    LinkGeneration,
    RadioId,
) {
    let dir = tempfile::tempdir().unwrap();
    let store = Arc::new(SqliteStore::open(StoragePaths::with_single_dir(dir.path())).unwrap());
    let mut engine = AppEngine::new(Arc::clone(&store));
    let (g, _) = drive_to_ready(
        &mut engine,
        ReadySpec {
            fw,
            ver,
            ..ReadySpec::standard(self_pk, name, contacts)
        },
    );
    let rid = engine.active().unwrap().radio_id().unwrap();
    (dir, store, engine, g, rid)
}

#[allow(dead_code)]
pub fn typed_contact(seed: u8, contact_type: ContactType, name: &str, hop: u8) -> MeshContact {
    MeshContact {
        public_key: pk(seed),
        contact_type,
        flags: ContactFlags(0),
        out_path: meshcore::MeshPath::direct(1, vec![hop]).unwrap(),
        advertised_name: name.into(),
        last_advertisement_secs: BASE_UNIX,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: BASE_UNIX,
    }
}

#[allow(dead_code)]
pub fn chat_contact(seed: u8, name: &str, out_path_length: u8, out_path: Vec<u8>) -> MeshContact {
    MeshContact {
        public_key: pk(seed),
        contact_type: ContactType::Chat,
        flags: ContactFlags(0),
        out_path: meshcore::MeshPath::from_wire_lossy(out_path_length, &out_path),
        advertised_name: name.into(),
        last_advertisement_secs: BASE_UNIX,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: BASE_UNIX,
    }
}

#[allow(dead_code)]
pub struct StaticSecretStore(pub [u8; 32], pub &'static str);

impl mc1_app::SecretStore for StaticSecretStore {
    fn load_secret(
        &self,
        public_key: PublicKey,
    ) -> Result<Option<SecretString>, mc1_app::SecretStoreError> {
        Ok((public_key.0 == self.0).then(|| SecretString::new(self.1)))
    }
    fn save_secret(&self, _: PublicKey, _: &SecretString) -> Result<(), mc1_app::SecretStoreError> {
        Ok(())
    }
    fn delete_secret(&self, _: PublicKey) -> Result<(), mc1_app::SecretStoreError> {
        Ok(())
    }
}
