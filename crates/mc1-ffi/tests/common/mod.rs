#![allow(dead_code)]

#[path = "../../../meshcore/tests/common/frames.rs"]
pub mod frames;

pub use frames::ok_frame;

use mc1_app::{EngineClock, SecretScope, WriteOutcome};
use mc1_codecs::{ChannelId, MonotonicMillis, PublicKey, RadioId, UnixSeconds};
use mc1_ffi::custom_types::UuidBytes;
use mc1_ffi::error::FfiError;
use mc1_ffi::events::*;
#[cfg(feature = "apple-swiftdata-migration")]
use mc1_ffi::migration::{FfiLocalMigrationWriter, FfiMigrationTable};
use mc1_ffi::mutations::PureStoreMutation;
use mc1_ffi::observer::{FfiEventBatch, Mc1EventObserver};
use mc1_ffi::ops::*;
use mc1_ffi::queries::*;
#[cfg(feature = "apple-swiftdata-migration")]
use mc1_ffi::runtime::FfiCancelToken;
use mc1_ffi::runtime::{FfiSecretLoadResult, FfiSecretStore, FfiSecretWriteResult, Mc1Runtime};
use mc1_store::backup::dto::{BluetoothAddress, DeviceDto, PairingState, RadioEndpoint};
#[cfg(feature = "apple-swiftdata-migration")]
use mc1_store::migration::DeviceMigrationRow;
use meshcore::{CommandCode, ContactFlags, ContactType, MeshContact, MeshPath};
use std::collections::{BTreeMap, VecDeque};
use std::future::Future;
use std::pin::pin;
use std::sync::{Arc, Condvar, Mutex};
use std::task::{Context, Poll, Wake};
use std::thread::{self, Thread};
use std::time::{Duration, Instant};
use tempfile::TempDir;

pub fn clk(monotonic_ms: u64, unix_secs: u32) -> EngineClock {
    EngineClock {
        monotonic: MonotonicMillis(monotonic_ms),
        unix: UnixSeconds(unix_secs),
    }
}

pub fn block_on<F: Future>(fut: F) -> F::Output {
    struct ThreadWaker(Thread);
    impl Wake for ThreadWaker {
        fn wake(self: Arc<Self>) {
            self.0.unpark();
        }
    }
    let waker = Arc::new(ThreadWaker(thread::current())).into();
    let mut cx = Context::from_waker(&waker);
    let mut fut = pin!(fut);
    loop {
        match fut.as_mut().poll(&mut cx) {
            Poll::Ready(out) => return out,
            Poll::Pending => thread::park(),
        }
    }
}

pub const UNIX: u32 = 1_700_000_000;
pub const PUB_SECRET: [u8; 16] = [
    0x8b, 0x33, 0x87, 0xe9, 0xc5, 0xcd, 0xea, 0x6a, 0xc9, 0xe5, 0xed, 0xba, 0xa1, 0x15, 0xcd, 0x72,
];

pub const DIRTY_MSG: u8 = 1 << 0;
pub const DIRTY_CONTACT: u8 = 1 << 1;
pub const DIRTY_CHAN: u8 = 1 << 2;
pub const DIRTY_ROOM: u8 = 1 << 3;
pub const DIRTY_WATCH: u8 = 1 << 4;
pub const DIRTY_DEV: u8 = 1 << 5;
pub const DIRTY_RX: u8 = 1 << 6;
pub const DIRTY_SET: u8 = 1 << 7;
pub const DIRTY_ALL: u8 = u8::MAX;

pub fn id(b: u8) -> UuidBytes {
    [b; 16]
}
pub fn rid(b: u8) -> RadioId {
    RadioId([b; 16])
}
pub fn cid(b: u8) -> ChannelId {
    ChannelId([b; 16])
}
pub fn pk(b: u8) -> [u8; 32] {
    [b; 32]
}
pub fn pubkey(b: u8) -> PublicKey {
    PublicKey([b; 32])
}
pub fn msg_sent(tag: [u8; 4], ms: u32) -> Vec<u8> {
    frames::message_sent_frame(0, tag, ms)
}
pub fn temp_paths() -> (TempDir, String, String) {
    let tmp = TempDir::new().expect("tempdir");
    let db = tmp.path().join("db").to_string_lossy().into_owned();
    let st = tmp.path().join("staging").to_string_lossy().into_owned();
    (tmp, db, st)
}
pub fn conv_dm(radio_id: RadioId, contact_id: UuidBytes) -> FfiConversationKey {
    FfiConversationKey::Direct {
        radio_id,
        contact_id,
    }
}
pub fn conv_ch(radio_id: RadioId, channel_id: ChannelId) -> FfiConversationKey {
    FfiConversationKey::Channel {
        radio_id,
        channel_id,
    }
}
pub fn conv_room(radio_id: RadioId, room_membership_id: UuidBytes) -> FfiConversationKey {
    FfiConversationKey::Room {
        radio_id,
        room_membership_id,
    }
}

#[cfg(feature = "apple-swiftdata-migration")]
pub fn ingest_json<T: serde::Serialize>(
    w: &FfiLocalMigrationWriter,
    table: FfiMigrationTable,
    rows: &[T],
    cancel: &Arc<FfiCancelToken>,
) -> u32 {
    w.ingest_json_batch(
        table,
        serde_json::to_string(rows).expect("serialize rows"),
        Arc::clone(cancel),
    )
    .expect("ingest")
}

#[derive(Default)]
struct ObsState {
    transport: VecDeque<TransportDirective>,
    events: VecDeque<PushEvent>,
    batches: Vec<FfiEventBatch>,
    paused: bool,
    blocked: bool,
}

pub struct TestObserver {
    state: Mutex<ObsState>,
    cv: Condvar,
}

impl TestObserver {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(ObsState::default()),
            cv: Condvar::new(),
        })
    }
    pub fn pause(&self) {
        self.state.lock().unwrap().paused = true;
    }
    pub fn resume(&self) {
        self.state.lock().unwrap().paused = false;
        self.cv.notify_all();
    }
    pub fn drain(&self) -> Vec<PushEvent> {
        self.state.lock().unwrap().events.drain(..).collect()
    }
    pub fn drain_transport(&self) -> Vec<TransportDirective> {
        self.state.lock().unwrap().transport.drain(..).collect()
    }
    pub fn batches(&self) -> Vec<FfiEventBatch> {
        std::mem::take(&mut self.state.lock().unwrap().batches)
    }
    pub fn wait_paused(&self) -> bool {
        let dl = Instant::now() + Duration::from_secs(2);
        let mut g = self.state.lock().unwrap();
        while !g.blocked {
            let Some(rem) = dl.checked_duration_since(Instant::now()) else {
                return false;
            };
            g = self.cv.wait_timeout(g, rem).unwrap().0;
        }
        true
    }
    pub fn wait_dirty_scopes<F: FnMut(u8) -> bool>(&self, mut pred: F) -> Option<u8> {
        let dl = Instant::now() + Duration::from_secs(5);
        let mut g = self.state.lock().unwrap();
        loop {
            if let Some(b) = g.batches.iter().find(|b| pred(b.union_dirty_scopes_bits())) {
                return Some(b.union_dirty_scopes_bits());
            }
            let rem = dl.checked_duration_since(Instant::now())?;
            g = self.cv.wait_timeout(g, rem).unwrap().0;
        }
    }
    pub fn wait_batch<F: FnMut(&FfiEventBatch) -> bool>(
        &self,
        mut pred: F,
    ) -> Option<FfiEventBatch> {
        let dl = Instant::now() + Duration::from_secs(5);
        let mut g = self.state.lock().unwrap();
        loop {
            if let Some(b) = g.batches.iter().find(|b| pred(b)) {
                return Some(b.clone());
            }
            let rem = dl.checked_duration_since(Instant::now())?;
            g = self.cv.wait_timeout(g, rem).unwrap().0;
        }
    }
    pub fn wait_deadline_update<F: FnMut(FfiDeadlineUpdate) -> bool>(
        &self,
        mut pred: F,
    ) -> Option<FfiDeadlineUpdate> {
        let dl = Instant::now() + Duration::from_secs(5);
        let mut g = self.state.lock().unwrap();
        loop {
            if let Some(b) = g.batches.iter().find(|b| pred(b.deadline_update)) {
                return Some(b.deadline_update);
            }
            let rem = dl.checked_duration_since(Instant::now())?;
            g = self.cv.wait_timeout(g, rem).unwrap().0;
        }
    }
    pub fn wait_for<F: FnMut(&PushEvent) -> bool>(&self, mut pred: F) -> Option<PushEvent> {
        let dl = Instant::now() + Duration::from_secs(5);
        let mut g = self.state.lock().unwrap();
        loop {
            if let Some(i) = g.events.iter().position(&mut pred) {
                return g.events.remove(i);
            }
            let rem = dl.checked_duration_since(Instant::now())?;
            g = self.cv.wait_timeout(g, rem).unwrap().0;
        }
    }
    pub fn wait_transport<F: FnMut(&TransportDirective) -> bool>(
        &self,
        mut pred: F,
    ) -> Option<TransportDirective> {
        let dl = Instant::now() + Duration::from_secs(5);
        let mut g = self.state.lock().unwrap();
        loop {
            if let Some(i) = g.transport.iter().position(&mut pred) {
                return g.transport.remove(i);
            }
            let rem = dl.checked_duration_since(Instant::now())?;
            g = self.cv.wait_timeout(g, rem).unwrap().0;
        }
    }
    pub fn wait_all<F: FnMut(&VecDeque<PushEvent>) -> bool>(&self, mut pred: F) -> bool {
        let dl = Instant::now() + Duration::from_secs(3);
        let mut g = self.state.lock().unwrap();
        loop {
            if pred(&g.events) {
                return true;
            }
            let Some(rem) = dl.checked_duration_since(Instant::now()) else {
                return pred(&g.events);
            };
            g = self.cv.wait_timeout(g, rem).unwrap().0;
        }
    }
    pub fn wait_all_transport<F: FnMut(&VecDeque<TransportDirective>) -> bool>(
        &self,
        mut pred: F,
    ) -> bool {
        let dl = Instant::now() + Duration::from_secs(3);
        let mut g = self.state.lock().unwrap();
        loop {
            if pred(&g.transport) {
                return true;
            }
            let Some(rem) = dl.checked_duration_since(Instant::now()) else {
                return pred(&g.transport);
            };
            g = self.cv.wait_timeout(g, rem).unwrap().0;
        }
    }
}

impl Mc1EventObserver for TestObserver {
    fn on_events(&self, batch: FfiEventBatch) {
        let mut g = self.state.lock().unwrap();
        while g.paused {
            g.blocked = true;
            self.cv.notify_all();
            g = self.cv.wait(g).unwrap();
        }
        g.blocked = false;
        g.transport.extend(batch.transport_control.iter().cloned());
        g.events.extend(batch.events.iter().cloned());
        g.batches.push(batch);
        self.cv.notify_all();
    }
}

pub struct ConnectedRadio {
    pub generation: u64,
    pub radio_id: RadioId,
    pub public_key: PublicKey,
}

#[derive(Default)]
pub struct TestSecretStore(Mutex<BTreeMap<(SecretScope, [u8; 32]), String>>);

impl TestSecretStore {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }
    pub fn insert(&self, scope: SecretScope, pk: [u8; 32], secret: &str) {
        self.0
            .lock()
            .unwrap()
            .insert((scope, pk), secret.to_owned());
    }
    pub fn get(&self, scope: SecretScope, pk: [u8; 32]) -> Option<String> {
        self.0.lock().unwrap().get(&(scope, pk)).cloned()
    }
}

impl FfiSecretStore for TestSecretStore {
    fn load_secret(&self, scope: SecretScope, pk: PublicKey) -> FfiSecretLoadResult {
        self.0
            .lock()
            .unwrap()
            .get(&(scope, pk.0))
            .map_or(FfiSecretLoadResult::NotFound, |s| {
                FfiSecretLoadResult::Found {
                    secret_utf8: s.as_bytes().to_vec(),
                }
            })
    }
    fn save_secret(
        &self,
        scope: SecretScope,
        pk: PublicKey,
        mut secret_utf8: Vec<u8>,
    ) -> FfiSecretWriteResult {
        use zeroize::Zeroize;
        let res = match std::str::from_utf8(&secret_utf8) {
            Ok(s) => {
                self.0.lock().unwrap().insert((scope, pk.0), s.to_owned());
                FfiSecretWriteResult::Ok
            }
            Err(_) => FfiSecretWriteResult::IoError {
                message: "invalid utf8".into(),
            },
        };
        secret_utf8.zeroize();
        res
    }
    fn delete_secret(&self, scope: SecretScope, pk: PublicKey) -> FfiSecretWriteResult {
        self.0.lock().unwrap().remove(&(scope, pk.0));
        FfiSecretWriteResult::Ok
    }
}

pub fn open_rt(
    db: String,
    st: String,
    obs: Arc<dyn Mc1EventObserver>,
) -> Result<Arc<Mc1Runtime>, FfiError> {
    Mc1Runtime::open(db, st, obs, TestSecretStore::new(), false)
}

pub struct TestEnv {
    pub tmp: TempDir,
    pub db: String,
    pub st: String,
    pub obs: Arc<TestObserver>,
    pub secrets: Arc<TestSecretStore>,
    pub rt: Arc<Mc1Runtime>,
}

impl TestEnv {
    pub fn open() -> Self {
        let (tmp, db, st) = temp_paths();
        let obs = TestObserver::new();
        let secrets = TestSecretStore::new();
        let rt = Mc1Runtime::open(
            db.clone(),
            st.clone(),
            Arc::clone(&obs) as _,
            Arc::clone(&secrets) as _,
            false,
        )
        .expect("open");
        Self {
            tmp,
            db,
            st,
            obs,
            secrets,
            rt,
        }
    }
    pub fn mutate_pure(&self, m: PureStoreMutation) {
        self.rt.apply_pure_store_mutation(m).expect("mutate_pure");
    }
    pub fn locked(&self, res: Result<(), FfiError>) {
        assert!(matches!(res, Err(FfiError::DeviceLocked)));
    }
    pub fn wait_ev<F: FnMut(&PushEvent) -> bool>(&self, pred: F) -> PushEvent {
        self.obs.wait_for(pred).expect("event")
    }
    pub fn has_ev<F: FnMut(&PushEvent) -> bool>(&self, pred: F) -> bool {
        self.obs.wait_for(pred).is_some()
    }
    pub fn has_dirty<F: Fn(u8) -> bool>(&self, pred: F) -> bool {
        self.obs.wait_dirty_scopes(pred).is_some()
    }
    pub fn clear(&self) {
        let _ = self.obs.drain();
        let _ = self.obs.drain_transport();
        let _ = self.obs.batches();
    }
    pub fn wait_send(&self, cmd: Option<CommandCode>) -> (u64, u64, Vec<u8>) {
        let ev = self
            .obs
            .wait_transport(|e| {
                matches!(
                    e,
                    TransportDirective::SendFrame { bytes, .. }
                        if cmd.is_none_or(|c| bytes.first() == Some(&c.as_byte()))
                )
            })
            .expect("send frame");
        match ev {
            TransportDirective::SendFrame {
                generation,
                write_id,
                bytes,
            } => (generation.0, write_id.0, bytes.to_vec()),
            _ => unreachable!(),
        }
    }
    pub fn reply(
        &self,
        cmd: Option<CommandCode>,
        replies: Vec<Vec<u8>>,
        mono: u64,
        unix: u32,
    ) -> (u64, u64, Vec<u8>) {
        let (g, w, b) = self.wait_send(cmd);
        ack_and_reply(&self.rt, g, w, replies, mono, unix);
        (g, w, b)
    }
    pub fn spawn_op<F, T>(
        &self,
        f: impl FnOnce(Arc<Mc1Runtime>) -> F + Send + 'static,
    ) -> thread::JoinHandle<T>
    where
        F: Future<Output = T> + 'static,
        T: Send + 'static,
    {
        let rt = Arc::clone(&self.rt);
        thread::spawn(move || block_on(f(rt)))
    }
    pub fn run_async<F, T>(
        &self,
        f: impl FnOnce(Arc<Mc1Runtime>) -> F + Send + 'static,
        replies: Vec<Vec<u8>>,
        mono: u64,
        unix: u32,
    ) -> Result<T, FfiError>
    where
        F: Future<Output = Result<T, FfiError>> + 'static,
        T: Send + 'static,
    {
        let h = self.spawn_op(f);
        self.reply(None, replies, mono, unix);
        h.join().expect("op thread")
    }
    pub fn add_contact(
        &self,
        key: [u8; 32],
        kind: ContactType,
        name: &str,
        path: Vec<u8>,
        mono: u64,
        unix: u32,
    ) {
        let contact = mesh_contact(key, kind, name, path).into();
        self.run_async(
            move |rt| async move {
                rt.apply_radio_write(FfiRadioWrite::AddContact { contact }, clk(mono, unix))
                    .await
            },
            vec![ok_frame()],
            mono + 5,
            unix,
        )
        .expect("add contact");
    }
    pub fn connect(&self, tid: [u8; 16], key: [u8; 32], name: &str, max_ch: u8) -> ConnectedRadio {
        self.connect_with_fw(tid, key, name, max_ch, 10)
    }
    pub fn connect_with_fw(
        &self,
        tid: [u8; 16],
        key: [u8; 32],
        name: &str,
        max_ch: u8,
        fw: u8,
    ) -> ConnectedRadio {
        let mut mono = 1_000u64;
        let endpoint = RadioEndpoint::Bluetooth {
            address: BluetoothAddress::CoreBluetoothUuid(tid),
            display_name: Some(name.into()),
        };
        let cgen = self
            .rt
            .transport_connected(Some(endpoint), None, mono, UNIX)
            .expect("connect");
        let (mut ready, mut synced, mut clocked) = (None, false, false);
        while !(ready.is_some() && synced && clocked) {
            let dl = Instant::now() + Duration::from_secs(5);
            let mut g = self.obs.state.lock().unwrap();
            if let Some(i) = g
                .transport
                .iter()
                .position(|e| matches!(e, TransportDirective::SendFrame { .. }))
            {
                let TransportDirective::SendFrame {
                    generation,
                    write_id,
                    bytes,
                } = g.transport.remove(i).unwrap()
                else {
                    unreachable!()
                };
                drop(g);
                let (cmd, r) =
                    handshake_replies_with_fw(&bytes, key, name, max_ch, fw, UNIX, vec![]);
                clocked |= cmd == Some(CommandCode::GetTime);
                mono += 10;
                ack_and_reply(&self.rt, generation.0, write_id.0, r, mono, UNIX);
            } else if let Some(i) = g.events.iter().position(|e| {
                matches!(
                    e,
                    PushEvent::SyncCompleted { .. }
                        | PushEvent::ConnectionStateChanged(EngineConnectionState::Ready { .. })
                )
            }) {
                match g.events.remove(i).unwrap() {
                    PushEvent::ConnectionStateChanged(EngineConnectionState::Ready {
                        generation,
                        radio_id,
                        public_key,
                        ..
                    }) => ready = Some((generation.0, radio_id, public_key)),
                    PushEvent::SyncCompleted { .. } => synced = true,
                    _ => {}
                }
            } else {
                let rem = dl
                    .checked_duration_since(Instant::now())
                    .expect("connect timeout");
                let _ = self.obs.cv.wait_timeout(g, rem).unwrap();
            }
        }
        let (generation, radio_id, public_key) = ready.unwrap();
        assert_eq!(generation, cgen);
        ConnectedRadio {
            generation,
            radio_id,
            public_key,
        }
    }
}

pub fn handshake_replies(
    bytes: &[u8],
    key: [u8; 32],
    name: &str,
    max_ch: u8,
    unix: u32,
    contacts: Vec<Vec<u8>>,
) -> (Option<CommandCode>, Vec<Vec<u8>>) {
    handshake_replies_with_fw(bytes, key, name, max_ch, 10, unix, contacts)
}

pub fn handshake_replies_with_fw(
    bytes: &[u8],
    key: [u8; 32],
    name: &str,
    max_ch: u8,
    fw: u8,
    unix: u32,
    contacts: Vec<Vec<u8>>,
) -> (Option<CommandCode>, Vec<Vec<u8>>) {
    let cmd = bytes.first().copied().and_then(CommandCode::from_byte);
    let r = match cmd {
        Some(CommandCode::AppStart) => vec![frames::self_info_frame(key, name)],
        Some(CommandCode::DeviceQuery) => vec![frames::device_info_frame(fw, 100, max_ch)],
        Some(CommandCode::GetTime) => vec![frames::current_time_frame(unix)],
        Some(CommandCode::GetAutoAddConfig) => {
            vec![vec![meshcore::ResponseCode::AutoAddConfig.as_byte(), 0, 0]]
        }
        Some(CommandCode::ExportPrivateKey) => vec![frames::err_frame(1)],
        Some(CommandCode::GetContacts) => {
            let mut v = vec![frames::contacts_start_frame(contacts.len() as u32)];
            v.extend(contacts);
            v.push(frames::contacts_end_frame(Some(UNIX)));
            v
        }
        Some(CommandCode::GetChannel) => {
            let i = bytes.get(1).copied().unwrap_or(0);
            let sec = if i == 0 { &PUB_SECRET } else { &[0; 16] };
            vec![frames::channel_info_frame(
                i,
                if i == 0 { "Public" } else { "" },
                sec,
            )]
        }
        Some(CommandCode::GetMessage) => vec![frames::no_more_messages_frame()],
        _ => vec![ok_frame()],
    };
    (cmd, r)
}

pub fn ack_and_reply(
    rt: &Mc1Runtime,
    gen_id: u64,
    wid: u64,
    replies: Vec<Vec<u8>>,
    mono: u64,
    unix: u32,
) {
    rt.write_completed(gen_id, wid, WriteOutcome::Acked, clk(mono, unix))
        .expect("wc");
    for bytes in replies {
        rt.inbound_frame(gen_id, bytes, clk(mono + 5, unix))
            .expect("rx");
    }
}

pub fn mesh_contact(
    key: [u8; 32],
    kind: ContactType,
    name: &str,
    out_path: Vec<u8>,
) -> MeshContact {
    let out_path = if out_path.is_empty() {
        MeshPath::flood()
    } else {
        MeshPath::direct(1, out_path).expect("valid 1-byte hop path")
    };
    MeshContact {
        public_key: key,
        contact_type: kind,
        flags: ContactFlags(0),
        out_path,
        advertised_name: name.into(),
        last_advertisement_secs: UNIX + 5,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: UNIX + 5,
    }
}

#[cfg(feature = "apple-swiftdata-migration")]
pub fn dev_row(
    id: UuidBytes,
    radio_id: UuidBytes,
    public_key: [u8; 32],
    name: &str,
) -> DeviceMigrationRow {
    DeviceMigrationRow {
        id,
        radio_id,
        public_key: public_key.to_vec(),
        node_name: name.into(),
        firmware_version: 10,
        firmware_version_string: "1.11.0".into(),
        manufacturer_name: "MC".into(),
        build_date: "2026-01-01".into(),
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
        multi_acks: 0,
        telemetry_mode_base: 0,
        telemetry_mode_loc: 0,
        telemetry_mode_env: 0,
        advert_location_policy: 0,
        last_connected: f64::from(UNIX),
        last_contact_sync: 0,
        is_active: true,
        ocv_preset: None,
        applied_radio_preset_id: None,
        custom_ocv_array_string: None,
        connection_methods: vec![],
        known_regions: vec![],
    }
}

pub fn device_dto(radio_id: RadioId, public_key: [u8; 32], name: &str) -> DeviceDto {
    DeviceDto {
        radio_id: radio_id.0,
        public_key: public_key.to_vec(),
        node_name: name.into(),
        firmware_version: 10,
        firmware_version_string: "1.11.0".into(),
        manufacturer_name: "MC".into(),
        build_date: "2026-01-01".into(),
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
        multi_acks: 0,
        telemetry_mode_base: 0,
        telemetry_mode_loc: 0,
        telemetry_mode_env: 0,
        advert_location_policy: 0,
        last_connected_ms: i64::from(UNIX) * 1_000,
        last_contact_sync: 0,
        pairing_state: PairingState::Paired,
        ocv_preset: None,
        applied_radio_preset_id: None,
        custom_ocv_array_string: None,
        endpoints: vec![],
        known_regions: vec![],
        config_updated_at_ms: 0,
        user_updated_at_ms: 0,
    }
}
