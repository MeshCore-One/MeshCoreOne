#[path = "../../../meshcore/tests/common/frames.rs"]
pub mod frames;

#[allow(unused_imports)]
pub use frames::{
    DeviceInfoSpec, FrameBuilder, SelfInfoSpec, ack_frame, advert_frame, channel_data_frame,
    channel_message_frame, contact_frame, contact_message_frame, contacts_end_frame,
    contacts_start_frame, current_time_frame, device_info_frame_with_model, disabled_frame,
    login_success_frame, message_sent_frame, no_more_messages_frame, ok_frame, private_key_frame,
    rx_log_frame, status_payload_bytes,
};

use std::collections::{BTreeMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use mc1_app::{
    AppEngine, ConnectionPhase, EngineClock, EngineEffect, EngineInput, SecretStore,
    SecretStoreError, SecretString, StepError, TransportDirective, WriteId, WriteOutcome,
};
use mc1_codecs::{LinkGeneration, MonotonicMillis, PublicKey, RadioId, UnixSeconds};
use mc1_store::backup::dto::{
    BluetoothAddress, BroadcastDeliveryStatus, DeviceDto, DmDeliveryStatus, MessageDto,
    MessagePayloadKind, MessageStatus, PairingState, RadioEndpoint, ReactionStatus,
    RoomMessageStatus,
};
use mc1_store::codec::uuid_v4::UuidBytes;
use mc1_store::db::StoragePaths;
use mc1_store::db::pool::SqliteStore;
use mc1_store::store::PendingSendTarget;
use mc1_store::store::watchlist::zc_vcontact_public_key;
use meshcore::{
    CommandCode, ContactFlags, ContactType, ErrorCode, MeshContact, ResponseCode, TextType,
};
use tempfile::TempDir;

pub const BASE_UNIX: u32 = 1_750_000_000;
pub const FIXED_EPOCH: u32 = 1_700_000_000;
pub type SentFrame = (LinkGeneration, WriteId, Vec<u8>);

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
                endpoint: Some(RadioEndpoint::Bluetooth {
                    address: BluetoothAddress::CoreBluetoothUuid(uuid(1)),
                    display_name: Some(name.into()),
                }),
                utc_offset_secs: None,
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
    fw: u8,
    max_contacts: u16,
    max_channels: u8,
    ver: &str,
    self_pk: [u8; 32],
    name: &str,
    t0: u64,
    u0: u32,
) -> (LinkGeneration, Vec<u8>) {
    let fx0 = engine
        .step(
            EngineInput::TransportConnected {
                endpoint: None,
                utc_offset_secs: None,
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
        scope: mc1_app::SecretScope,
        public_key: PublicKey,
    ) -> Result<Option<SecretString>, mc1_app::SecretStoreError> {
        Ok(
            (scope == mc1_app::SecretScope::RemoteAdmin && public_key.0 == self.0)
                .then(|| SecretString::new(self.1)),
        )
    }
    fn save_secret(
        &self,
        _: mc1_app::SecretScope,
        _: PublicKey,
        _: &SecretString,
    ) -> Result<(), mc1_app::SecretStoreError> {
        Ok(())
    }
    fn delete_secret(
        &self,
        _: mc1_app::SecretScope,
        _: PublicKey,
    ) -> Result<(), mc1_app::SecretStoreError> {
        Ok(())
    }
}

#[derive(Default)]
pub struct TestSecretStore {
    pub secrets: Mutex<BTreeMap<(mc1_app::SecretScope, PublicKey), String>>,
    pub deleted: Mutex<Vec<(mc1_app::SecretScope, PublicKey)>>,
    pub locked: AtomicBool,
    pub loads: AtomicUsize,
}

#[allow(dead_code)]
impl TestSecretStore {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }
    pub fn insert(&self, scope: mc1_app::SecretScope, pk: PublicKey, secret: &str) {
        self.secrets
            .lock()
            .unwrap()
            .insert((scope, pk), secret.to_owned());
    }
    pub fn get(&self, scope: mc1_app::SecretScope, pk: &PublicKey) -> Option<String> {
        self.secrets.lock().unwrap().get(&(scope, *pk)).cloned()
    }
    pub fn set_locked(&self, locked: bool) {
        self.locked.store(locked, Ordering::SeqCst);
    }
    pub fn take_deleted(&self) -> Vec<(mc1_app::SecretScope, PublicKey)> {
        std::mem::take(&mut *self.deleted.lock().unwrap())
    }
}

impl SecretStore for TestSecretStore {
    fn load_secret(
        &self,
        scope: mc1_app::SecretScope,
        pk: PublicKey,
    ) -> Result<Option<SecretString>, SecretStoreError> {
        self.loads.fetch_add(1, Ordering::SeqCst);
        if self.locked.load(Ordering::SeqCst) {
            return Err(SecretStoreError::DeviceLocked);
        }
        Ok(self
            .secrets
            .lock()
            .unwrap()
            .get(&(scope, pk))
            .map(SecretString::new))
    }
    fn save_secret(
        &self,
        scope: mc1_app::SecretScope,
        pk: PublicKey,
        s: &SecretString,
    ) -> Result<(), SecretStoreError> {
        if self.locked.load(Ordering::SeqCst) {
            return Err(SecretStoreError::DeviceLocked);
        }
        self.secrets
            .lock()
            .unwrap()
            .insert((scope, pk), s.as_str().to_owned());
        Ok(())
    }
    fn delete_secret(
        &self,
        scope: mc1_app::SecretScope,
        pk: PublicKey,
    ) -> Result<(), SecretStoreError> {
        self.secrets.lock().unwrap().remove(&(scope, pk));
        self.deleted.lock().unwrap().push((scope, pk));
        Ok(())
    }
}

#[allow(dead_code)]
pub fn open_engine_with_secrets() -> (TempDir, Arc<SqliteStore>, Arc<TestSecretStore>, AppEngine) {
    let dir = tempfile::tempdir().expect("tempdir");
    let paths = StoragePaths::with_single_dir(dir.path());
    let store = Arc::new(SqliteStore::open(paths).expect("open"));
    let secrets = TestSecretStore::new();
    let engine = AppEngine::with_secret_store(Arc::clone(&store), Arc::clone(&secrets) as _);
    (dir, store, secrets, engine)
}

#[allow(dead_code)]
pub fn open_engine() -> (TempDir, Arc<SqliteStore>, AppEngine) {
    let (dir, store, _, engine) = open_engine_with_secrets();
    (dir, store, engine)
}

#[allow(dead_code)]
pub fn seed_uuid(index: u32) -> UuidBytes {
    let mut b = [0u8; 16];
    (b[0], b[6], b[8]) = (0x20, 0x40, 0x80);
    b[10..14].copy_from_slice(&index.to_be_bytes());
    b
}

#[allow(dead_code)]
pub fn seed_pubkey(byte: u8) -> [u8; 32] {
    let mut b = [0u8; 32];
    (b[0], b[1], b[31]) = (byte, byte ^ 0x5A, byte);
    b
}

#[allow(dead_code)]
pub fn clock(ms: u64, unix_offset: u32) -> EngineClock {
    EngineClock {
        monotonic: MonotonicMillis(ms),
        unix: UnixSeconds(FIXED_EPOCH + unix_offset),
    }
}

#[allow(dead_code)]
pub fn rx_raw(
    e: &mut AppEngine,
    generation: LinkGeneration,
    bytes: Vec<u8>,
    clk: EngineClock,
) -> Vec<EngineEffect> {
    e.step(EngineInput::InboundFrame { generation, bytes }, clk)
        .expect("inbound")
}

#[allow(dead_code)]
pub fn rx_ack(
    e: &mut AppEngine,
    g: LinkGeneration,
    b: Vec<u8>,
    clk: EngineClock,
) -> Vec<SentFrame> {
    let effs = rx_raw(e, g, b, clk);
    ack_writes(e, &effs, clk)
}

#[allow(dead_code)]
pub fn tick(e: &mut AppEngine, clk: EngineClock) -> Vec<EngineEffect> {
    e.step(EngineInput::Tick, clk).expect("tick")
}

#[allow(dead_code)]
pub fn fixture_path(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../fixtures/engine")
        .join(name)
}

#[allow(dead_code)]
pub fn load_fixture(name: &str) -> serde_json::Value {
    let raw = std::fs::read_to_string(fixture_path(name)).expect("read fixture");
    serde_json::from_str::<serde_json::Value>(&raw).expect("parse fixture")["payload"].clone()
}

#[allow(dead_code, clippy::too_many_arguments)]
pub fn make_test_message_dto(
    id: UuidBytes,
    radio_id: RadioId,
    contact_id: Option<UuidBytes>,
    channel_id: Option<UuidBytes>,
    text: &str,
    timestamp: u32,
    direction: i64,
    status: MessageStatus,
) -> MessageDto {
    let f = false;
    let ts_ms = i64::from(timestamp) * 1_000;
    MessageDto {
        ack_code: None,
        admitted_seq: 0,
        channel_id,
        contact_id,
        contains_self_mention: f,
        created_at_ms: ts_ms,
        deduplication_key: None,
        direction,
        failure_seen: f,
        has_inline_media: mc1_codecs::media::has_inline_media_text(text),
        has_wire_send_time: true,
        heard_repeats: 0,
        id,
        link_preview_fetched: f,
        link_preview_icon_data: None,
        link_preview_image_data: None,
        link_preview_title: None,
        link_preview_url: None,
        max_retry_attempts: 0,
        media_blob: None,
        media_sha256: None,
        mention_seen: f,
        path_length: 0,
        path_nodes: None,
        payload_kind: MessagePayloadKind::Text,
        radio_id: radio_id.0,
        reaction_summary: None,
        region_scope: None,
        region_scope_matches: Vec::new(),
        reply_to_id: None,
        retry_attempt: 0,
        round_trip_time: None,
        route_type: None,
        rssi: None,
        send_count: 0,
        sender_key_prefix: None,
        sender_node_name: None,
        sender_timestamp: Some(timestamp),
        snr: None,
        sort_date_ms: ts_ms,
        status,
        text: text.to_owned(),
        text_type: 0,
        timestamp,
        timestamp_corrected: f,
        transport_raw_value: None,
        updated_at_ms: 0,
    }
}

#[allow(dead_code)]
pub fn decode_hex(hex: &str) -> Vec<u8> {
    assert_eq!(hex.len() % 2, 0);
    (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).expect("hex"))
        .collect()
}

#[allow(dead_code)]
pub fn hex_lower(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

#[allow(dead_code)]
pub fn make_clamped_key64(fill: u8) -> [u8; 64] {
    let mut k = [fill; 64];
    (k[0], k[31]) = (k[0] & 0xF8, (k[31] & 0x3F) | 0x40);
    while matches!(ed25519_public_key_from_expanded(&k)[0], 0x00 | 0xFF) {
        k[1] = k[1].wrapping_add(1);
    }
    k
}

#[allow(dead_code)]
pub fn ed25519_public_key_from_expanded(key: &[u8; 64]) -> [u8; 32] {
    let scalar: [u8; 32] = key[..32].try_into().expect("64B expanded key");
    curve25519_dalek::edwards::EdwardsPoint::mul_base_clamped(scalar)
        .compress()
        .to_bytes()
}

#[allow(dead_code)]
pub fn ack_writes_collect(
    e: &mut AppEngine,
    effs: &[EngineEffect],
    clk: EngineClock,
    extra: &mut Vec<EngineEffect>,
) -> Vec<SentFrame> {
    let (mut sent, mut q) = (Vec::new(), VecDeque::from_iter(effs.iter().cloned()));
    while let Some(eff) = q.pop_front() {
        if let EngineEffect::Transport(TransportDirective::SendFrame {
            generation,
            write_id,
            bytes,
        }) = eff
        {
            let comp = e
                .step(
                    EngineInput::WriteCompleted {
                        generation,
                        write_id,
                        outcome: WriteOutcome::Acked,
                    },
                    clk,
                )
                .expect("ack");
            q.extend(
                comp.iter()
                    .filter(|x| {
                        matches!(
                            x,
                            EngineEffect::Transport(TransportDirective::SendFrame { .. })
                        )
                    })
                    .cloned(),
            );
            extra.extend(comp);
            sent.push((generation, write_id, bytes.to_vec()));
        }
    }
    sent
}

#[allow(dead_code)]
pub fn ack_writes(e: &mut AppEngine, effs: &[EngineEffect], clk: EngineClock) -> Vec<SentFrame> {
    ack_writes_collect(e, effs, clk, &mut Vec::new())
}

#[allow(dead_code, clippy::too_many_arguments)]
fn drive_sync_loop(
    engine: &mut AppEngine,
    g: LinkGeneration,
    initial: &[EngineEffect],
    clk: EngineClock,
    max_iters: usize,
    stop_ready: bool,
    priv_key: Option<[u8; 64]>,
    contacts: &[MeshContact],
    channels: &[(u8, String, [u8; 16])],
) -> (EngineClock, Vec<SentFrame>, Vec<EngineEffect>) {
    let (mut cur, mut post) = (clk, Vec::new());
    let mut out = if stop_ready {
        initial.to_vec()
    } else {
        Vec::new()
    };
    let mut pending = ack_writes_collect(engine, initial, cur, &mut out);
    for _ in 0..max_iters {
        let ph = engine.active().map(|a| a.phase());
        if pending.is_empty() {
            if if stop_ready {
                ph == Some(ConnectionPhase::Ready)
            } else {
                ph != Some(ConnectionPhase::Syncing)
            } {
                break;
            }
            let Some(dl) = engine.next_deadline() else {
                break;
            };
            cur.monotonic = dl;
            let effs = tick(engine, cur);
            pending.extend(ack_writes_collect(engine, &effs, cur, &mut out));
            out.extend(effs);
            continue;
        }
        let mut next = Vec::new();
        for (lg, wid, bytes) in pending {
            let op = bytes.first().copied();
            if stop_ready
                && ph == Some(ConnectionPhase::Ready)
                && matches!(op, Some(0x02 | 0x03 | 0x3E | 0x36))
            {
                post.push((lg, wid, bytes));
                continue;
            }
            let replies = match op {
                Some(0x17) => {
                    vec![priv_key.map_or_else(|| frames::err_frame(0x01), private_key_frame)]
                }
                Some(0x04) => {
                    let ts = if stop_ready { cur.unix.0 } else { 0 };
                    let mut v = vec![contacts_start_frame(contacts.len() as u32)];
                    v.extend(contacts.iter().map(contact_frame));
                    v.push(contacts_end_frame(Some(ts)));
                    v
                }
                Some(0x1F) => {
                    let idx = bytes.get(1).copied().unwrap_or(0);
                    let (n, s) = channels
                        .iter()
                        .find(|(i, _, _)| *i == idx)
                        .map_or(("", [0; 16]), |(_, n, s)| (n.as_str(), *s));
                    vec![frames::channel_info_frame(idx, n, &s)]
                }
                Some(0x0A) => vec![no_more_messages_frame()],
                Some(0x05) => vec![current_time_frame(cur.unix.0)],
                Some(0x3B) => vec![vec![ResponseCode::AutoAddConfig.as_byte(), 0, 0]],
                _ => vec![ok_frame()],
            };
            for r in replies {
                let effs = rx_raw(engine, g, r, cur);
                next.extend(ack_writes_collect(engine, &effs, cur, &mut out));
                out.extend(effs);
            }
        }
        pending = next;
    }
    (cur, post, out)
}

#[allow(dead_code)]
pub fn drive_empty_sync(
    e: &mut AppEngine,
    g: LinkGeneration,
    init: &[EngineEffect],
    clk: EngineClock,
) -> Vec<EngineEffect> {
    drive_sync_loop(e, g, init, clk, 64, false, None, &[], &[]).2
}

#[allow(dead_code)]
pub fn complete_handshake(
    engine: &mut AppEngine,
    pk: [u8; 32],
    name: &str,
    fw: u8,
    endpoint: Option<RadioEndpoint>,
    clk: EngineClock,
) -> (LinkGeneration, Vec<EngineEffect>, Vec<u8>) {
    complete_handshake_with_contacts(engine, pk, name, fw, endpoint, &[], clk)
}

#[allow(dead_code, clippy::too_many_arguments)]
pub fn complete_handshake_with_contacts(
    engine: &mut AppEngine,
    pk: [u8; 32],
    name: &str,
    fw: u8,
    endpoint: Option<RadioEndpoint>,
    contacts: &[MeshContact],
    clk: EngineClock,
) -> (LinkGeneration, Vec<EngineEffect>, Vec<u8>) {
    complete_handshake_with_state(engine, pk, name, fw, endpoint, contacts, &[], clk)
}

#[allow(dead_code, clippy::too_many_arguments)]
pub fn complete_handshake_with_state(
    engine: &mut AppEngine,
    pk: [u8; 32],
    name: &str,
    fw: u8,
    endpoint: Option<RadioEndpoint>,
    contacts: &[MeshContact],
    channels: &[(u8, String, [u8; 16])],
    clk: EngineClock,
) -> (LinkGeneration, Vec<EngineEffect>, Vec<u8>) {
    let (mut all, mut ops) = (Vec::new(), Vec::new());
    let mut rec = |e: &mut AppEngine, effs: &[EngineEffect]| {
        ops.extend(
            ack_writes(e, effs, clk)
                .into_iter()
                .filter_map(|(_, _, b)| b.first().copied()),
        );
        all.extend_from_slice(effs);
    };
    let e0 = engine
        .step(
            EngineInput::TransportConnected {
                endpoint,
                utc_offset_secs: None,
            },
            clk,
        )
        .expect("conn");
    let g = engine.active().expect("active").generation();
    rec(engine, &e0);
    let e1 = rx_raw(engine, g, frames::device_info_frame(fw, 100, 8), clk);
    rec(engine, &e1);
    let e2 = rx_raw(engine, g, frames::self_info_frame(pk, name), clk);
    let seed = if e2
        .iter()
        .any(|e| matches!(e, EngineEffect::Transport(TransportDirective::SendFrame { bytes, .. }) if bytes.first() == Some(&0x36)))
    {
        rec(engine, &e2);
        let e3 = rx_raw(engine, g, ok_frame(), clk);
        all.extend(e3.clone());
        e3
    } else {
        all.extend(e2.clone());
        e2
    };
    if engine
        .active()
        .is_some_and(|a| a.phase() == ConnectionPhase::Syncing)
    {
        all.extend(drive_sync_loop(engine, g, &seed, clk, 64, false, None, contacts, channels).2);
    }
    (g, all, ops)
}

#[allow(dead_code)]
pub fn mesh_contact_for(
    public_key: [u8; 32],
    name: &str,
    contact_type: ContactType,
    out_path_length: u8,
    out_path: Vec<u8>,
    flags: u8,
) -> MeshContact {
    MeshContact {
        public_key,
        contact_type,
        flags: ContactFlags(flags),
        out_path: meshcore::MeshPath::from_wire_lossy(out_path_length, &out_path),
        advertised_name: name.to_owned(),
        last_advertisement_secs: FIXED_EPOCH,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: FIXED_EPOCH,
    }
}

#[allow(dead_code, clippy::too_many_arguments)]
pub fn seed_session_dto(
    store: &SqliteStore,
    id: UuidBytes,
    radio_id: RadioId,
    pk: [u8; 32],
    name: &str,
    role: u8,
    has_connected_before: bool,
    permission_level: u8,
    last_sync_timestamp: u32,
    notification_level: i64,
) {
    let (radio_id, public_key, name) = (radio_id.0, pk.to_vec(), name.to_owned());
    let (last_connected_ms, notification_level) = (
        has_connected_before.then_some(i64::from(FIXED_EPOCH) * 1_000),
        notification_level as u8,
    );
    store
        .with_write_tx(|tx| {
            if role == mc1_store::store::rooms::REMOTE_NODE_ROLE_ROOM_SERVER {
                tx.execute(
                    "INSERT INTO room_memberships (id, radio_id, public_key, name, latitude, longitude, permission_level_raw_value, last_connected_ms, unread_count, notification_level, is_pinned, last_message_date_ms)
                     VALUES (?1,?2,?3,?4,0.0,0.0,?5,?6,0,?7,0,NULL)
                     ON CONFLICT(id) DO UPDATE SET
                         radio_id=excluded.radio_id, public_key=excluded.public_key, name=excluded.name,
                         permission_level_raw_value=excluded.permission_level_raw_value,
                         last_connected_ms=excluded.last_connected_ms, notification_level=excluded.notification_level;",
                    (
                        &id[..],
                        &radio_id[..],
                        &public_key,
                        &name,
                        permission_level,
                        last_connected_ms,
                        notification_level,
                    ),
                )?;
                if last_sync_timestamp > 0 {
                    tx.execute(
                        "INSERT INTO local_room_sync_cursors (room_membership_id, last_sync_timestamp_secs)
                         VALUES (?1, ?2)
                         ON CONFLICT(room_membership_id) DO UPDATE SET
                             last_sync_timestamp_secs = excluded.last_sync_timestamp_secs;",
                        (&id[..], last_sync_timestamp),
                    )?;
                }
            } else {
                tx.execute(
                    "INSERT INTO remote_admin_targets (id, radio_id, public_key, name, role_raw_value, latitude, longitude, permission_level_raw_value, last_connected_ms)
                     VALUES (?1,?2,?3,?4,?5,0.0,0.0,?6,?7)
                     ON CONFLICT(id) DO UPDATE SET
                         radio_id=excluded.radio_id, public_key=excluded.public_key, name=excluded.name,
                         role_raw_value=excluded.role_raw_value, permission_level_raw_value=excluded.permission_level_raw_value,
                         last_connected_ms=excluded.last_connected_ms;",
                    (
                        &id[..],
                        &radio_id[..],
                        &public_key,
                        &name,
                        role,
                        permission_level,
                        last_connected_ms,
                    ),
                )?;
            }
            Ok(())
        })
        .expect("save session");
}

#[allow(dead_code, clippy::too_many_arguments)]
pub fn drive_to_ready_with(
    engine: &mut AppEngine,
    pk: [u8; 32],
    self_name: &str,
    fw: u8,
    model: &str,
    priv_key: Option<[u8; 64]>,
    contacts: &[MeshContact],
    channels: &[(u8, String, [u8; 16])],
    clk: EngineClock,
) -> (
    LinkGeneration,
    EngineClock,
    Vec<SentFrame>,
    Vec<EngineEffect>,
) {
    let e0 = engine
        .step(
            EngineInput::TransportConnected {
                endpoint: None,
                utc_offset_secs: None,
            },
            clk,
        )
        .unwrap();
    let g = engine.active().unwrap().generation();
    let _ = ack_writes(engine, &e0, clk);
    let max_ch = channels
        .iter()
        .map(|(i, _, _)| i.saturating_add(1))
        .max()
        .unwrap_or(1);
    let e1 = rx_raw(
        engine,
        g,
        device_info_frame_with_model(fw, 100, max_ch, model),
        clk,
    );
    let _ = ack_writes(engine, &e1, clk);
    let e2 = rx_raw(engine, g, frames::self_info_frame(pk, self_name), clk);
    let (cur, post, all) =
        drive_sync_loop(engine, g, &e2, clk, 128, true, priv_key, contacts, channels);
    assert_eq!(engine.active().unwrap().phase(), ConnectionPhase::Ready);
    (g, cur, post, all)
}

#[allow(dead_code)]
pub fn seed_device(radio_id: UuidBytes, pk: [u8; 32], name: &str) -> DeviceDto {
    DeviceDto {
        radio_id,
        public_key: pk.to_vec(),
        node_name: name.to_owned(),
        firmware_version: 11,
        firmware_version_string: "1.11.0".to_owned(),
        manufacturer_name: "TestRadio".to_owned(),
        build_date: "2026-01-01".to_owned(),
        max_contacts: 100,
        max_channels: 8,
        frequency: 915_000,
        bandwidth: 250_000,
        spreading_factor: 10,
        coding_rate: 5,
        tx_power: 20,
        max_tx_power: 22,
        latitude: 0.0,
        longitude: 0.0,
        ble_pin: 123_456,
        client_repeat: false,
        path_hash_mode: 0,
        default_flood_scope_name: None,
        pre_repeat_frequency: None,
        pre_repeat_bandwidth: None,
        pre_repeat_spreading_factor: None,
        pre_repeat_coding_rate: None,
        manual_add_contacts: false,
        auto_add_config: 0,
        auto_add_max_hops: 0,
        multi_acks: 2,
        telemetry_mode_base: 2,
        telemetry_mode_loc: 0,
        telemetry_mode_env: 0,
        advert_location_policy: 0,
        last_connected_ms: i64::from(FIXED_EPOCH) * 1_000,
        last_contact_sync: 0,
        ocv_preset: Some("liIon".to_owned()),
        custom_ocv_array_string: None,
        endpoints: Vec::new(),
        pairing_state: PairingState::Ghost,
        known_regions: Vec::new(),
        applied_radio_preset_id: None,
        config_updated_at_ms: 0,
        user_updated_at_ms: 0,
    }
}

#[allow(dead_code)]
pub fn seed_vcontact(store: &SqliteStore, rid: RadioId, self_pk: [u8; 32]) -> [u8; 32] {
    let vk = zc_vcontact_public_key(&self_pk).unwrap();
    let mc = mesh_contact_for(vk, "V-Self", ContactType::Chat, 0, Vec::new(), 0);
    let _ = store.save_contact_from_frame(rid.0, &mc).unwrap();
    vk
}

#[allow(dead_code)]
pub fn seed_connected_remote_session(
    store: &SqliteStore,
    engine: &mut AppEngine,
    id: UuidBytes,
    rid: RadioId,
    pk: [u8; 32],
) {
    seed_session_dto(store, id, rid, pk, "Room", 3, true, 1, 0, 0);
    engine.mark_room_membership_connected(rid, id);
}

#[allow(dead_code)]
pub fn is_remote_session_connected(engine: &AppEngine, sid: UuidBytes) -> bool {
    engine
        .connected_room_memberships()
        .values()
        .any(|set| set.contains(&sid))
        || engine
            .connected_remote_admin_targets()
            .values()
            .any(|set| set.contains(&sid))
}

#[allow(dead_code)]
pub fn assert_engine_invariants(
    engine: &AppEngine,
    store: &SqliteStore,
    ctrl: Option<RadioId>,
    ctx: &str,
) {
    let chk = |cond: bool, msg: &str| assert!(cond, "{ctx}: {msg}");
    if let Some(a) = engine.active()
        && let Some(rid) = a.radio_id()
    {
        for r in store.fetch_pending_sends(rid.0).expect("pending") {
            chk(r.radio_id == rid.0, "pending send leaked radio_id");
            match r.target {
                PendingSendTarget::TextSend { message_id, .. }
                | PendingSendTarget::DatagramSend { message_id, .. } => {
                    if let Some(m) = store.fetch_message(message_id).expect("msg") {
                        chk(m.radio_id == rid.0, "pending send cross-radio msg");
                        let bad = r.ack_deadline_ms.is_none()
                            && r.attempt_count.unwrap_or(0) > 0
                            && m.status.is_failed();
                        chk(!bad, "retained attempted row for FAILED");
                    } else {
                        chk(
                            r.ack_deadline_ms.is_none(),
                            "orphaned ACK-owner pending send",
                        );
                    }
                }
                PendingSendTarget::ReactionSend { reaction_id, .. } => {
                    if let Some(rxn) = store.fetch_reaction(reaction_id).expect("reaction") {
                        chk(rxn.radio_id == rid.0, "pending send cross-radio reaction");
                        let bad = r.ack_deadline_ms.is_none()
                            && r.attempt_count.unwrap_or(0) > 0
                            && rxn.status == ReactionStatus::OutgoingFailed;
                        chk(!bad, "retained attempted row for FAILED reaction");
                    } else {
                        chk(
                            r.ack_deadline_ms.is_none(),
                            "orphaned ACK-owner reaction send",
                        );
                    }
                }
                PendingSendTarget::RoomPostSend { room_message_id } => {
                    if let Some(rm) = store.fetch_room_message(room_message_id).expect("room msg") {
                        let bad = r.ack_deadline_ms.is_none()
                            && r.attempt_count.unwrap_or(0) > 0
                            && rm.status.is_failed();
                        chk(!bad, "retained attempted row for FAILED room post");
                    } else {
                        chk(r.ack_deadline_ms.is_none(), "orphaned ACK-owner room send");
                    }
                }
            }
        }
    }
    if let Some(c) = ctrl {
        chk(
            store.fetch_pending_sends(c.0).expect("ctrl").is_empty(),
            "ctrl radio pending sends",
        );
    }
    let arid = engine.active().and_then(|a| a.radio_id());
    if (engine.active().is_none() || arid.is_some())
        && let Ok(devs) = store.fetch_devices()
    {
        for d in devs.into_iter().filter(|d| {
            arid.is_none_or(|r| r.0 != d.radio_id) && ctrl.is_none_or(|c| c.0 != d.radio_id)
        }) {
            let targets = store
                .fetch_remote_admin_targets(d.radio_id)
                .expect("targets");
            chk(
                targets
                    .iter()
                    .all(|t| !engine.is_remote_admin_target_connected(RadioId(d.radio_id), t.id)),
                "disconnected radio has connected remote admin target",
            );
            for p in store.fetch_pending_sends(d.radio_id).expect("disc pending") {
                if p.ack_deadline_ms.is_none() && p.attempt_count.unwrap_or(0) > 0 {
                    match p.target {
                        PendingSendTarget::TextSend { message_id, .. }
                        | PendingSendTarget::DatagramSend { message_id, .. } => {
                            if let Some(m) = store.fetch_message(message_id).expect("msg") {
                                chk(!m.status.is_failed(), "disconnected retained FAILED");
                            }
                        }
                        PendingSendTarget::ReactionSend { reaction_id, .. } => {
                            if let Some(r) = store.fetch_reaction(reaction_id).expect("reaction") {
                                chk(
                                    r.status != ReactionStatus::OutgoingFailed,
                                    "disconnected retained FAILED reaction",
                                );
                            }
                        }
                        PendingSendTarget::RoomPostSend { room_message_id } => {
                            if let Some(rm) =
                                store.fetch_room_message(room_message_id).expect("room msg")
                            {
                                chk(
                                    !rm.status.is_failed(),
                                    "disconnected retained FAILED room post",
                                );
                            }
                        }
                    }
                }
            }
        }
    }
    let q = |sql: &str, p: &[i64]| {
        store
            .with_read(|c| match p {
                [a] => Ok(c.query_row(sql, [a], |r| r.get::<_, i64>(0))?),
                [a, b] => Ok(c.query_row(sql, [a, b], |r| r.get::<_, i64>(0))?),
                _ => Ok(c.query_row(sql, [], |r| r.get::<_, i64>(0))?),
            })
            .expect("sql")
    };
    chk(
        q(
            "SELECT COUNT(*) FROM local_pending_sends WHERE (kind = 'datagram_send' OR (kind IN ('text_send', 'reaction_send') AND channel_id IS NOT NULL)) AND ack_deadline_ms IS NOT NULL;",
            &[],
        ) == 0,
        "ch ack_deadline",
    );
    if engine
        .active()
        .is_some_and(|a| a.phase() == ConnectionPhase::Ready)
    {
        chk(
            store
                .with_read(|c| {
                    Ok(c.query_row(
                        "SELECT COUNT(*) FROM local_pending_sends ps JOIN messages m ON m.id = ps.message_id WHERE m.status = ?1;",
                        [DmDeliveryStatus::Delivered.as_sql_str()],
                        |r| r.get::<_, i64>(0),
                    )?)
                })
                .expect("sql")
                == 0,
            "DELIVERED pending_send",
        );
        chk(
            q(
                "SELECT COUNT(*) FROM local_pending_sends ps JOIN reactions r ON r.id = ps.reaction_id WHERE r.status_raw_value = ?1;",
                &[ReactionStatus::OutgoingDelivered.as_i64()],
            ) == 0,
            "DELIVERED reaction pending_send",
        );
        chk(
            store
                .with_read(|c| {
                    Ok(c.query_row(
                        "SELECT COUNT(*) FROM local_pending_sends ps JOIN room_messages rm ON rm.id = ps.room_message_id WHERE rm.status = ?1 AND rm.ack_code IS NOT NULL;",
                        [RoomMessageStatus::Outgoing(BroadcastDeliveryStatus::Sent).as_sql_str()],
                        |r| r.get::<_, i64>(0),
                    )?)
                })
                .expect("sql")
                == 0,
            "DELIVERED room post pending_send",
        );
        chk(
            store
                .with_read(|c| {
                    Ok(c.query_row(
                        "SELECT COUNT(*) FROM local_pending_sends ps JOIN messages m ON m.id = ps.message_id WHERE (ps.kind = 'datagram_send' OR (ps.kind = 'text_send' AND ps.channel_id IS NOT NULL)) AND ps.is_resend = 0 AND COALESCE(ps.attempt_count, 0) > 0 AND m.status = ?1;",
                        [BroadcastDeliveryStatus::Sent.as_sql_str()],
                        |r| r.get::<_, i64>(0),
                    )?)
                })
                .expect("sql")
                == 0,
            "non-resend ch > 0",
        );
    }
    chk(
        q(
            "SELECT COUNT(*) FROM messages m JOIN contacts c ON c.id = m.contact_id WHERE m.radio_id != c.radio_id;",
            &[],
        ) == 0,
        "messages/contacts leak",
    );
    chk(
        q(
            "SELECT COUNT(*) FROM local_pending_sends ps JOIN messages m ON m.id = ps.message_id WHERE ps.radio_id != m.radio_id;",
            &[],
        ) == 0,
        "pending_sends/messages leak",
    );
    chk(
        q(
            "SELECT COUNT(*) FROM local_pending_sends ps JOIN reactions r ON r.id = ps.reaction_id WHERE ps.radio_id != r.radio_id;",
            &[],
        ) == 0,
        "pending_sends/reactions leak",
    );
    chk(
        q(
            "SELECT COUNT(*) FROM local_pending_sends ps JOIN room_messages rm ON rm.id = ps.room_message_id JOIN room_memberships rm2 ON rm2.id = rm.room_membership_id WHERE ps.radio_id != rm2.radio_id;",
            &[],
        ) == 0,
        "pending_sends/room_messages leak",
    );
}

#[allow(dead_code)]
fn aes128_encrypt_block(key: &[u8; 16], block: &mut [u8; 16]) {
    const SBOX: [u8; 256] = [
        0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab,
        0x76, 0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4,
        0x72, 0xc0, 0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71,
        0xd8, 0x31, 0x15, 0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2,
        0xeb, 0x27, 0xb2, 0x75, 0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6,
        0xb3, 0x29, 0xe3, 0x2f, 0x84, 0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb,
        0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf, 0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45,
        0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8, 0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5,
        0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2, 0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44,
        0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73, 0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a,
        0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb, 0xe0, 0x32, 0x3a, 0x0a, 0x49,
        0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79, 0xe7, 0xc8, 0x37, 0x6d,
        0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08, 0xba, 0x78, 0x25,
        0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a, 0x70, 0x3e,
        0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e, 0xe1,
        0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
        0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb,
        0x16,
    ];
    const RCON: [u8; 10] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36];
    let xtime = |a: u8| (a << 1) ^ if (a & 0x80) != 0 { 0x1b } else { 0 };

    let mut rk = [0u8; 176];
    rk[..16].copy_from_slice(key);
    for i in 4..44 {
        let mut t = [
            rk[(i - 1) * 4],
            rk[(i - 1) * 4 + 1],
            rk[(i - 1) * 4 + 2],
            rk[(i - 1) * 4 + 3],
        ];
        if i % 4 == 0 {
            t = [
                SBOX[usize::from(t[1])] ^ RCON[i / 4 - 1],
                SBOX[usize::from(t[2])],
                SBOX[usize::from(t[3])],
                SBOX[usize::from(t[0])],
            ];
        }
        for j in 0..4 {
            rk[i * 4 + j] = rk[(i - 4) * 4 + j] ^ t[j];
        }
    }

    for i in 0..16 {
        block[i] ^= rk[i];
    }
    for round in 1..=10 {
        for b in block.iter_mut() {
            *b = SBOX[usize::from(*b)];
        }
        (block[1], block[5], block[9], block[13]) = (block[5], block[9], block[13], block[1]);
        (block[2], block[6], block[10], block[14]) = (block[10], block[14], block[2], block[6]);
        (block[3], block[7], block[11], block[15]) = (block[15], block[3], block[7], block[11]);
        if round < 10 {
            for col in 0..4 {
                let i = col * 4;
                let (a, b, c, d) = (block[i], block[i + 1], block[i + 2], block[i + 3]);
                let t = a ^ b ^ c ^ d;
                block[i] ^= t ^ xtime(a ^ b);
                block[i + 1] ^= t ^ xtime(b ^ c);
                block[i + 2] ^= t ^ xtime(c ^ d);
                block[i + 3] ^= t ^ xtime(d ^ a);
            }
        }
        let off = round * 16;
        for i in 0..16 {
            block[i] ^= rk[off + i];
        }
    }
}

#[allow(dead_code)]
fn aes_ecb_encrypt_and_hmac2(aes_key: &[u8; 16], mac_key: &[u8], pt: &[u8]) -> ([u8; 2], Vec<u8>) {
    use sha2::{Digest, Sha256};

    let mut buf = vec![0u8; pt.len().div_ceil(16).max(1) * 16];
    buf[..pt.len()].copy_from_slice(pt);
    for chunk in buf.as_chunks_mut::<16>().0 {
        aes128_encrypt_block(aes_key, chunk);
    }

    let mut k = [0u8; 64];
    if mac_key.len() > 64 {
        k[..32].copy_from_slice(&Sha256::digest(mac_key));
    } else {
        k[..mac_key.len()].copy_from_slice(mac_key);
    }
    let mut ipad = [0x36u8; 64];
    let mut opad = [0x5cu8; 64];
    for i in 0..64 {
        ipad[i] ^= k[i];
        opad[i] ^= k[i];
    }
    let mut inner = Sha256::new();
    inner.update(ipad);
    inner.update(&buf);
    let inner_hash = inner.finalize();
    let mut outer = Sha256::new();
    outer.update(opad);
    outer.update(inner_hash);
    let tag = outer.finalize();
    ([tag[0], tag[1]], buf)
}

#[allow(dead_code)]
pub fn test_encrypt_dm_with_shared_secret(
    dest: u8,
    src: u8,
    ts: u32,
    type_attempt: u8,
    author: Option<[u8; 4]>,
    text: &str,
    shared: &[u8; 32],
) -> Vec<u8> {
    let mut pt = [&ts.to_le_bytes()[..], &[type_attempt]].concat();
    if let Some(p) = author {
        pt.extend_from_slice(&p);
    }
    pt.extend_from_slice(text.as_bytes());
    let key16: [u8; 16] = shared[..16].try_into().unwrap();
    let (tag, buf) = aes_ecb_encrypt_and_hmac2(&key16, shared, &pt);
    [&[dest, src][..], &tag, &buf].concat()
}

#[allow(dead_code)]
pub fn test_encrypt_group_data(secret: &[u8; 16], data_type: u16, data: &[u8]) -> Vec<u8> {
    let pt = [&data_type.to_le_bytes()[..], &[data.len() as u8], data].concat();
    let (tag, buf) = aes_ecb_encrypt_and_hmac2(secret, secret, &pt);
    let hash = meshcore::channel_hash_bytes(secret);
    [&[hash][..], &tag, &buf].concat()
}

#[allow(dead_code)]
pub fn test_encrypt_channel_raw(secret: &[u8; 16], ts: u32, text: &str, path: &[u8]) -> Vec<u8> {
    let pt = [&ts.to_le_bytes()[..], &[0], text.as_bytes()].concat();
    let (tag, buf) = aes_ecb_encrypt_and_hmac2(secret, secret, &pt);
    let hdr = (meshcore::RouteType::Flood.as_byte() & 0x03)
        | ((meshcore::PayloadType::GroupText.as_byte() & 0x0F) << 2);
    [
        &[hdr, path.len() as u8][..],
        path,
        &[meshcore::channel_hash_bytes(secret)],
        &tag,
        &buf,
    ]
    .concat()
}

#[allow(unused_imports)]
pub mod raw {
    pub use super::frames::*;
    pub use super::{
        FIXED_EPOCH, SentFrame, TestSecretStore, ack_writes, ack_writes_collect,
        assert_engine_invariants, clock, complete_handshake, complete_handshake_with_contacts,
        complete_handshake_with_state, decode_hex, drive_empty_sync, drive_to_ready_with,
        ed25519_public_key_from_expanded, fixture_path, hex_lower, is_remote_session_connected,
        load_fixture, make_clamped_key64, make_test_message_dto, mesh_contact_for, open_engine,
        open_engine_with_secrets, rx_ack, rx_raw as rx, seed_connected_remote_session, seed_device,
        seed_pubkey, seed_session_dto, seed_uuid, seed_vcontact, test_encrypt_channel_raw,
        test_encrypt_dm_with_shared_secret, test_encrypt_group_data, tick,
    };
}
