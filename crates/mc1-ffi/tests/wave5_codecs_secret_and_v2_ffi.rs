mod common;

use common::{
    DIRTY_CHAN, DIRTY_CONTACT, DIRTY_MSG, DIRTY_ROOM, TestEnv, TestObserver, UNIX, clk, id, pk,
    temp_paths,
};
use mc1_app::{LoginPasswordPersistence, LoginPasswordSource, SecretScope, SecretString};
use mc1_codecs::{ChannelId, ContactId, PublicKey, Seed32};
use mc1_ffi::codecs::{
    BatteryTier, EditablePathHop, LowBatteryAlertPolicy, MaidenheadPrecision, MeasurementSystem,
    OcvCurveValidationError, OcvPreset, PathEncodingError, PathSaveRejection,
    QuickReplyCodecPathSeparator, QuickReplyCodecTemplateKind, QuickReplyCodecToken,
    QuickReplyCodecZeroHopStyle, QuickReplyPathFormat, QuickReplyResolution, QuickReplySegment,
    QuickReplyTemplate, all_ocv_preset_infos, all_quick_reply_tokens, build_maidenhead_grid,
    decode_maidenhead, decode_path_len, derive_device_uuid, encode_custom_ocv_array,
    encode_editable_path, encode_maidenhead, encode_path_len, estimate_battery_percent,
    evaluate_low_battery_alerts, extract_channel_message_original_fields,
    format_lora_bandwidth_khz, format_trace_hex_path, group_text_rx_log_frame_byte_count,
    hashtag_channel_secret, inferred_trace_hash_width, insert_editable_hop,
    measurement_system_for_locale, mecp_display_text, mecp_normalize_locale, mecp_render_lines,
    mecp_searchable_text_localized, mecp_supported_locales, move_editable_hop,
    nearest_lora_bandwidth_hz, normalize_editable_hop, ocv_preset_for_manufacturer,
    ocv_preset_info, ocv_voltage_to_percent, parse_channel_message, parse_custom_ocv_array,
    parse_editable_hex_hops, parse_trace_hex_path, remove_editable_hop,
    resolve_quick_reply_detailed, reverse_editable_hops, sample_quick_reply_context,
    standard_lora_bandwidths_hz, try_encode_path_len, validate_editable_path_save,
    validate_expanded_private_key, validate_ocv_curve,
};
use mc1_ffi::error::FfiError;
use mc1_ffi::mutations::{FfiOcvPatch, FfiStringPatch, PureStoreMutation};
use mc1_ffi::ops::FfiRemoteLoginTarget;
use mc1_ffi::queries::{
    FfiChannelQuery, FfiContactQuery, FfiConversationKey, FfiGlobalSearchScope,
    FfiRoomMembershipQuery,
};
use mc1_ffi::runtime::{
    FfiCancelToken, FfiSecretLoadResult, FfiSecretStore, FfiSecretWriteResult, Mc1Runtime,
};
use mc1_ffi::v2_types::{FfiConversationTarget, FfiMessagePageDirection, FfiMessageSearchFilter};
use mc1_store::FloodScope;
use mc1_store::store::message_search::SearchConversationKind;
use meshcore::{CommandCode, ContactType, TraceHashWidth};
use std::collections::BTreeSet;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, Instant};

fn wait_flag(mu: &Mutex<bool>, cv: &Condvar, label: &str) {
    let dl = Instant::now() + Duration::from_secs(5);
    let mut g = mu.lock().unwrap();
    while !*g {
        let rem = dl
            .checked_duration_since(Instant::now())
            .unwrap_or_else(|| panic!("timed out waiting for {label}"));
        g = cv.wait_timeout(g, rem).unwrap().0;
    }
}

fn login_room(
    env: &TestEnv,
    gen_id: u64,
    room_pk: [u8; 32],
    name: &str,
    pw: &str,
    mono: u64,
    unix: u32,
) -> [u8; 16] {
    env.add_contact(room_pk, ContactType::Room, name, vec![], mono - 20, unix);
    let room_contact = env
        .rt
        .fetch_contacts(
            mc1_codecs::RadioId(env.rt.fetch_devices().unwrap()[0].radio_id),
            mc1_ffi::queries::FfiContactListFilter::All,
        )
        .unwrap()
        .into_iter()
        .find(|c| c.public_key == room_pk)
        .expect("room contact");
    let target = FfiRemoteLoginTarget::JoinRoom {
        contact_id: room_contact.id,
        password: LoginPasswordSource::Explicit(SecretString::new(pw)),
        password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
        use_flood_override: false,
    };
    let h = env.spawn_op(move |rt| async move {
        rt.login_remote(target, None, clk(mono, unix), None).await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![common::msg_sent([0x11; 4], 5_000)],
        mono + 5,
        unix,
    );
    let ok = common::frames::login_success_frame(room_pk[..6].try_into().unwrap(), false, 1, 2);
    env.rt
        .inbound_frame(gen_id, ok, clk(mono + 10, unix))
        .expect("login ok");
    h.join().expect("join login").expect("login result").id
}

// ---------------------------------------------------------------------------
// 1. Decoupled FfiSecretStore
// ---------------------------------------------------------------------------

type SavedSecretEntry = (SecretScope, [u8; 32], Vec<u8>);

struct LatchSecretStore {
    entered_mu: Mutex<bool>,
    entered_cv: Condvar,
    release_mu: Mutex<bool>,
    release_cv: Condvar,
    saved: Mutex<Vec<SavedSecretEntry>>,
}

impl LatchSecretStore {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            entered_mu: Mutex::new(false),
            entered_cv: Condvar::new(),
            release_mu: Mutex::new(false),
            release_cv: Condvar::new(),
            saved: Mutex::new(Vec::new()),
        })
    }

    fn wait_entered(&self) {
        wait_flag(&self.entered_mu, &self.entered_cv, "save_secret entry");
    }

    fn release(&self) {
        *self.release_mu.lock().unwrap() = true;
        self.release_cv.notify_all();
    }

    fn saved_count(&self) -> usize {
        self.saved.lock().unwrap().len()
    }
}

impl FfiSecretStore for LatchSecretStore {
    fn load_secret(&self, _scope: SecretScope, _pk: PublicKey) -> FfiSecretLoadResult {
        FfiSecretLoadResult::NotFound
    }

    fn save_secret(
        &self,
        scope: SecretScope,
        pk: PublicKey,
        secret_utf8: Vec<u8>,
    ) -> FfiSecretWriteResult {
        *self.entered_mu.lock().unwrap() = true;
        self.entered_cv.notify_all();
        wait_flag(&self.release_mu, &self.release_cv, "save_secret release");
        self.saved.lock().unwrap().push((scope, pk.0, secret_utf8));
        FfiSecretWriteResult::Ok
    }

    fn delete_secret(&self, _scope: SecretScope, _pk: PublicKey) -> FfiSecretWriteResult {
        FfiSecretWriteResult::Ok
    }
}

#[test]
fn decoupled_secret_store_stall_does_not_block_engine_worker() {
    let (_tmp, db, st) = temp_paths();
    let obs = TestObserver::new();
    let secrets = LatchSecretStore::new();
    let rt = Mc1Runtime::open(
        db,
        st,
        Arc::clone(&obs) as _,
        Arc::clone(&secrets) as _,
        false,
    )
    .expect("open");

    let env_connect = {
        let mut mono = 1_000u64;
        let endpoint = mc1_store::backup::dto::RadioEndpoint::Bluetooth {
            address: mc1_store::backup::dto::BluetoothAddress::CoreBluetoothUuid(id(0xA1)),
            display_name: Some("LatchRadio".into()),
        };
        let cgen = rt
            .transport_connected(Some(endpoint), None, mono, UNIX)
            .expect("connect");
        let (mut ready, mut synced, mut clocked) = (None, false, false);
        while !(ready.is_some() && synced && clocked) {
            if let Some(ev) =
                obs.wait_transport(|e| matches!(e, mc1_app::TransportDirective::SendFrame { .. }))
            {
                let mc1_app::TransportDirective::SendFrame {
                    generation,
                    write_id,
                    bytes,
                } = ev
                else {
                    unreachable!()
                };
                let (cmd, r) =
                    common::handshake_replies(&bytes, pk(0xA1), "LatchRadio", 4, UNIX, vec![]);
                clocked |= cmd == Some(CommandCode::GetTime);
                mono += 10;
                common::ack_and_reply(&rt, generation.0, write_id.0, r, mono, UNIX);
            } else if let Some(ev) = obs.wait_for(|e| {
                matches!(
                    e,
                    mc1_ffi::events::PushEvent::SyncCompleted { .. }
                        | mc1_ffi::events::PushEvent::ConnectionStateChanged(
                            mc1_ffi::events::EngineConnectionState::Ready { .. }
                        )
                )
            }) {
                match ev {
                    mc1_ffi::events::PushEvent::ConnectionStateChanged(
                        mc1_ffi::events::EngineConnectionState::Ready {
                            generation,
                            radio_id,
                            ..
                        },
                    ) => ready = Some((generation.0, radio_id)),
                    mc1_ffi::events::PushEvent::SyncCompleted { .. } => synced = true,
                    _ => {}
                }
            }
        }
        assert_eq!(ready.unwrap().0, cgen);
        ready.unwrap()
    };
    let (gen_id, radio_id) = env_connect;
    let room_pk = pk(0xA2);

    // Seed Room contact so JoinRoom creates a room_memberships row & uses SecretScope::RoomMember.
    let rt_add = Arc::clone(&rt);
    let add_contact =
        common::mesh_contact(room_pk, ContactType::Room, "StalledRoom", vec![]).into();
    let add_h = std::thread::spawn(move || {
        common::block_on(rt_add.apply_radio_write(
            mc1_ffi::ops::FfiRadioWrite::AddContact {
                contact: add_contact,
            },
            clk(4_000, UNIX + 5),
        ))
    });
    let mc1_app::TransportDirective::SendFrame {
        generation: add_gen,
        write_id: add_wid,
        ..
    } = obs
        .wait_transport(|e| {
            matches!(
                e,
                mc1_app::TransportDirective::SendFrame { bytes, .. }
                    if bytes.first() == Some(&CommandCode::UpdateContact.as_byte())
            )
        })
        .expect("send add contact")
    else {
        unreachable!()
    };
    common::ack_and_reply(
        &rt,
        add_gen.0,
        add_wid.0,
        vec![common::ok_frame()],
        4_005,
        UNIX + 5,
    );
    add_h.join().expect("join add").expect("add ok");
    let room_contact = rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id,
            public_key: room_pk.to_vec(),
        })
        .unwrap()
        .expect("room contact");

    let rt_login = Arc::clone(&rt);
    let login_h = std::thread::spawn(move || {
        common::block_on(rt_login.login_remote(
            FfiRemoteLoginTarget::JoinRoom {
                contact_id: room_contact.id,
                password: LoginPasswordSource::Explicit(SecretString::new("stall-pw")),
                password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                use_flood_override: false,
            },
            None,
            clk(5_000, UNIX + 10),
            None,
        ))
    });
    let send = obs
        .wait_transport(|e| {
            matches!(
                e,
                mc1_app::TransportDirective::SendFrame { bytes, .. }
                    if bytes.first() == Some(&CommandCode::SendLogin.as_byte())
            )
        })
        .expect("send login");
    let mc1_app::TransportDirective::SendFrame {
        generation,
        write_id,
        ..
    } = send
    else {
        unreachable!()
    };
    common::ack_and_reply(
        &rt,
        generation.0,
        write_id.0,
        vec![common::msg_sent([0x11; 4], 5_000)],
        5_005,
        UNIX + 10,
    );
    rt.inbound_frame(
        gen_id,
        common::frames::login_success_frame(room_pk[..6].try_into().unwrap(), false, 1, 2),
        clk(5_010, UNIX + 10),
    )
    .expect("login ok");

    // Block until foreign save_secret is actively stalled on the secret worker thread.
    secrets.wait_entered();

    // Engine worker and read queries MUST proceed without blocking while save_secret is stalled!
    let start = Instant::now();
    rt.tick(clk(5_100, UNIX + 11)).expect("tick while stalled");
    let snap = rt
        .fetch_conversation_list_snapshot(radio_id, None)
        .expect("snapshot while stalled");
    assert_eq!(snap.rooms.len(), 1);
    assert!(start.elapsed() < Duration::from_secs(2));

    // Releasing the latch completes the save cleanly.
    secrets.release();
    let outcome = login_h.join().expect("join").expect("login outcome");
    assert_eq!(outcome.scope, SecretScope::RoomMember);

    let dl = Instant::now() + Duration::from_secs(3);
    while secrets.saved_count() == 0 && Instant::now() < dl {
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(secrets.saved_count(), 1);
    rt.shutdown();
}

struct ReentrantSecretStore {
    runtime: OnceLock<Arc<Mc1Runtime>>,
    radio_id: OnceLock<mc1_codecs::RadioId>,
    reentered_ok: AtomicBool,
    save_calls: AtomicUsize,
}

impl ReentrantSecretStore {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            runtime: OnceLock::new(),
            radio_id: OnceLock::new(),
            reentered_ok: AtomicBool::new(false),
            save_calls: AtomicUsize::new(0),
        })
    }
}

impl FfiSecretStore for ReentrantSecretStore {
    fn load_secret(&self, _scope: SecretScope, _pk: PublicKey) -> FfiSecretLoadResult {
        FfiSecretLoadResult::NotFound
    }

    fn save_secret(
        &self,
        _scope: SecretScope,
        _pk: PublicKey,
        _secret_utf8: Vec<u8>,
    ) -> FfiSecretWriteResult {
        self.save_calls.fetch_add(1, Ordering::SeqCst);
        if let (Some(rt), Some(rid)) = (self.runtime.get(), self.radio_id.get()) {
            rt.tick(clk(6_100, UNIX + 20)).expect("reentrant tick");
            let snap = rt
                .fetch_conversation_list_snapshot(*rid, None)
                .expect("reentrant snapshot");
            assert_eq!(snap.radio_id, *rid);
            self.reentered_ok.store(true, Ordering::SeqCst);
        }
        FfiSecretWriteResult::Ok
    }

    fn delete_secret(&self, _scope: SecretScope, _pk: PublicKey) -> FfiSecretWriteResult {
        FfiSecretWriteResult::Ok
    }
}

#[test]
fn reentrant_secret_store_callback_does_not_deadlock() {
    let (_tmp, db, st) = temp_paths();
    let obs = TestObserver::new();
    let secrets = ReentrantSecretStore::new();
    let rt = Mc1Runtime::open(
        db,
        st,
        Arc::clone(&obs) as _,
        Arc::clone(&secrets) as _,
        false,
    )
    .expect("open");
    let _ = secrets.runtime.set(Arc::clone(&rt));

    let mut mono = 1_000u64;
    let endpoint = mc1_store::backup::dto::RadioEndpoint::Bluetooth {
        address: mc1_store::backup::dto::BluetoothAddress::CoreBluetoothUuid(id(0xB1)),
        display_name: Some("ReentrantRadio".into()),
    };
    rt.transport_connected(Some(endpoint), None, mono, UNIX)
        .expect("connect");
    let (mut ready, mut synced, mut clocked) = (None, false, false);
    while !(ready.is_some() && synced && clocked) {
        if let Some(mc1_app::TransportDirective::SendFrame {
            generation,
            write_id,
            bytes,
        }) = obs.wait_transport(|e| matches!(e, mc1_app::TransportDirective::SendFrame { .. }))
        {
            let (cmd, r) =
                common::handshake_replies(&bytes, pk(0xB1), "ReentrantRadio", 4, UNIX, vec![]);
            clocked |= cmd == Some(CommandCode::GetTime);
            mono += 10;
            common::ack_and_reply(&rt, generation.0, write_id.0, r, mono, UNIX);
        } else if let Some(ev) = obs.wait_for(|e| {
            matches!(
                e,
                mc1_ffi::events::PushEvent::SyncCompleted { .. }
                    | mc1_ffi::events::PushEvent::ConnectionStateChanged(
                        mc1_ffi::events::EngineConnectionState::Ready { .. }
                    )
            )
        }) {
            match ev {
                mc1_ffi::events::PushEvent::ConnectionStateChanged(
                    mc1_ffi::events::EngineConnectionState::Ready {
                        generation,
                        radio_id,
                        ..
                    },
                ) => ready = Some((generation.0, radio_id)),
                mc1_ffi::events::PushEvent::SyncCompleted { .. } => synced = true,
                _ => {}
            }
        }
    }
    let (gen_id, radio_id) = ready.unwrap();
    let _ = secrets.radio_id.set(radio_id);

    let room_pk = pk(0xB2);
    let rt_login = Arc::clone(&rt);
    let login_h = std::thread::spawn(move || {
        common::block_on(rt_login.login_remote(
            FfiRemoteLoginTarget::Node {
                public_key: PublicKey(room_pk),
                role: 3,
                name: "ReentrantRoom".into(),
                password: LoginPasswordSource::Explicit(SecretString::new("reent-pw")),
                password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                require_admin: false,
                is_background: false,
                use_flood_override: false,
            },
            None,
            clk(6_000, UNIX + 15),
            None,
        ))
    });
    let mc1_app::TransportDirective::SendFrame {
        generation,
        write_id,
        ..
    } = obs
        .wait_transport(|e| {
            matches!(
                e,
                mc1_app::TransportDirective::SendFrame { bytes, .. }
                    if bytes.first() == Some(&CommandCode::SendLogin.as_byte())
            )
        })
        .expect("send login")
    else {
        unreachable!()
    };
    common::ack_and_reply(
        &rt,
        generation.0,
        write_id.0,
        vec![common::msg_sent([0x11; 4], 5_000)],
        6_005,
        UNIX + 15,
    );
    rt.inbound_frame(
        gen_id,
        common::frames::login_success_frame(room_pk[..6].try_into().unwrap(), false, 1, 2),
        clk(6_010, UNIX + 15),
    )
    .expect("login ok");
    login_h.join().expect("join").expect("login ok");

    let dl = Instant::now() + Duration::from_secs(3);
    while !secrets.reentered_ok.load(Ordering::SeqCst) && Instant::now() < dl {
        std::thread::sleep(Duration::from_millis(10));
    }
    assert!(secrets.reentered_ok.load(Ordering::SeqCst));
    assert!(secrets.save_calls.load(Ordering::SeqCst) >= 1);
    rt.shutdown();
}

struct LockAwareSecretStore {
    host_locked: AtomicBool,
    load_calls: AtomicUsize,
    fifo_writes: Mutex<Vec<([u8; 32], String)>>,
}

impl LockAwareSecretStore {
    fn new(initially_locked: bool) -> Arc<Self> {
        Arc::new(Self {
            host_locked: AtomicBool::new(initially_locked),
            load_calls: AtomicUsize::new(0),
            fifo_writes: Mutex::new(Vec::new()),
        })
    }

    fn set_locked(&self, locked: bool) {
        self.host_locked.store(locked, Ordering::SeqCst);
    }

    fn writes(&self) -> Vec<([u8; 32], String)> {
        self.fifo_writes.lock().unwrap().clone()
    }
}

impl FfiSecretStore for LockAwareSecretStore {
    fn load_secret(&self, _scope: SecretScope, _pk: PublicKey) -> FfiSecretLoadResult {
        self.load_calls.fetch_add(1, Ordering::SeqCst);
        if self.host_locked.load(Ordering::SeqCst) {
            FfiSecretLoadResult::DeviceLocked
        } else {
            FfiSecretLoadResult::NotFound
        }
    }

    fn save_secret(
        &self,
        _scope: SecretScope,
        pk: PublicKey,
        secret_utf8: Vec<u8>,
    ) -> FfiSecretWriteResult {
        if self.host_locked.load(Ordering::SeqCst) {
            return FfiSecretWriteResult::DeviceLocked;
        }
        self.fifo_writes
            .lock()
            .unwrap()
            .push((pk.0, String::from_utf8(secret_utf8).expect("utf8 secret")));
        FfiSecretWriteResult::Ok
    }

    fn delete_secret(&self, _scope: SecretScope, _pk: PublicKey) -> FfiSecretWriteResult {
        if self.host_locked.load(Ordering::SeqCst) {
            return FfiSecretWriteResult::DeviceLocked;
        }
        FfiSecretWriteResult::Ok
    }
}

#[test]
fn device_locked_queues_fifo_outbox_flushes_on_unlock_and_zeroizes_cache() {
    let (_tmp, db, st) = temp_paths();
    let obs = TestObserver::new();
    // Host keychain rejects writes with DeviceLocked initially so ops remain in local_pending_secret_ops.
    let secrets = LockAwareSecretStore::new(true);
    let rt = Mc1Runtime::open(
        db,
        st,
        Arc::clone(&obs) as _,
        Arc::clone(&secrets) as _,
        false,
    )
    .expect("open");

    let mut mono = 1_000u64;
    let endpoint = mc1_store::backup::dto::RadioEndpoint::Bluetooth {
        address: mc1_store::backup::dto::BluetoothAddress::CoreBluetoothUuid(id(0xC1)),
        display_name: Some("LockRadio".into()),
    };
    rt.transport_connected(Some(endpoint), None, mono, UNIX)
        .expect("connect");
    let (mut ready, mut synced, mut clocked) = (None, false, false);
    while !(ready.is_some() && synced && clocked) {
        if let Some(mc1_app::TransportDirective::SendFrame {
            generation,
            write_id,
            bytes,
        }) = obs.wait_transport(|e| matches!(e, mc1_app::TransportDirective::SendFrame { .. }))
        {
            let (cmd, r) =
                common::handshake_replies(&bytes, pk(0xC1), "LockRadio", 4, UNIX, vec![]);
            clocked |= cmd == Some(CommandCode::GetTime);
            mono += 10;
            common::ack_and_reply(&rt, generation.0, write_id.0, r, mono, UNIX);
        } else if let Some(ev) = obs.wait_for(|e| {
            matches!(
                e,
                mc1_ffi::events::PushEvent::SyncCompleted { .. }
                    | mc1_ffi::events::PushEvent::ConnectionStateChanged(
                        mc1_ffi::events::EngineConnectionState::Ready { .. }
                    )
            )
        }) {
            match ev {
                mc1_ffi::events::PushEvent::ConnectionStateChanged(
                    mc1_ffi::events::EngineConnectionState::Ready {
                        generation,
                        radio_id,
                        ..
                    },
                ) => ready = Some((generation.0, radio_id)),
                mc1_ffi::events::PushEvent::SyncCompleted { .. } => synced = true,
                _ => {}
            }
        }
    }
    let (gen_id, _rid) = ready.unwrap();

    // Perform two logins while host store returns DeviceLocked -> both stay queued FIFO.
    let (pk1, pk2) = (pk(0xC2), pk(0xC3));
    for (i, (rpk, name, pw)) in [(pk1, "Room1", "pw-1"), (pk2, "Room2", "pw-2")]
        .into_iter()
        .enumerate()
    {
        let rt_login = Arc::clone(&rt);
        let m = 7_000 + (i as u64) * 100;
        let h = std::thread::spawn(move || {
            common::block_on(rt_login.login_remote(
                FfiRemoteLoginTarget::Node {
                    public_key: PublicKey(rpk),
                    role: 3,
                    name: name.into(),
                    password: LoginPasswordSource::Explicit(SecretString::new(pw)),
                    password_persistence: LoginPasswordPersistence::StoreOrDelete {
                        remember: true,
                    },
                    require_admin: false,
                    is_background: false,
                    use_flood_override: false,
                },
                None,
                clk(m, UNIX + 30 + i as u32),
                None,
            ))
        });
        let mc1_app::TransportDirective::SendFrame {
            generation,
            write_id,
            ..
        } = obs
            .wait_transport(|e| {
                matches!(
                    e,
                    mc1_app::TransportDirective::SendFrame { bytes, .. }
                        if bytes.first() == Some(&CommandCode::SendLogin.as_byte())
                )
            })
            .expect("send login")
        else {
            unreachable!()
        };
        common::ack_and_reply(
            &rt,
            generation.0,
            write_id.0,
            vec![common::msg_sent([0x11; 4], 5_000)],
            m + 5,
            UNIX + 30 + i as u32,
        );
        rt.inbound_frame(
            gen_id,
            common::frames::login_success_frame(rpk[..6].try_into().unwrap(), false, 1, 2),
            clk(m + 10, UNIX + 30 + i as u32),
        )
        .expect("login ok");
        h.join().expect("join").expect("login ok");
    }

    // Nothing flushed yet because host store returned DeviceLocked.
    std::thread::sleep(Duration::from_millis(80));
    assert!(secrets.writes().is_empty());

    // Lock runtime: cache must be zeroized and locked load_secret must reject without touching host.
    let loads_before_lock = secrets.load_calls.load(Ordering::SeqCst);
    rt.handle_device_locked(7_500, UNIX + 40).expect("lock");
    let locked_err = common::block_on(rt.login_remote(
        FfiRemoteLoginTarget::Node {
            public_key: PublicKey(pk1),
            role: 3,
            name: "Room1".into(),
            password: LoginPasswordSource::StoredRequired,
            password_persistence: LoginPasswordPersistence::PreserveStored,
            require_admin: false,
            is_background: false,
            use_flood_override: false,
        },
        None,
        clk(7_510, UNIX + 41),
        None,
    ));
    assert!(matches!(locked_err, Err(FfiError::DeviceLocked)));
    assert_eq!(secrets.load_calls.load(Ordering::SeqCst), loads_before_lock);

    // Unlock host store and notify runtime -> FIFO writes flush in exact order.
    secrets.set_locked(false);
    rt.notify_protected_data_available();
    let dl = Instant::now() + Duration::from_secs(3);
    while secrets.writes().len() < 2 && Instant::now() < dl {
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(
        secrets.writes(),
        vec![(pk1, "pw-1".to_owned()), (pk2, "pw-2".to_owned())]
    );
    rt.shutdown();
}

// ---------------------------------------------------------------------------
// 2. Distinct Vanity Keygen Errors & Identity / Radio Helpers
// ---------------------------------------------------------------------------

#[test]
fn vanity_keygen_distinct_errors_and_identity_radio_helpers() {
    let cancel = FfiCancelToken::new();
    let seed = Seed32::new([0x42; 32]);

    assert!(matches!(
        mc1_ffi::generate_vanity_keypair(seed.clone(), Some("ZZZZ".into()), Arc::clone(&cancel)),
        Err(FfiError::KeygenInvalidPrefix { .. })
    ));
    assert!(matches!(
        mc1_ffi::generate_vanity_keypair(seed.clone(), Some("00".into()), Arc::clone(&cancel)),
        Err(FfiError::KeygenReservedPrefix { .. })
    ));
    assert!(matches!(
        mc1_ffi::generate_vanity_keypair(seed.clone(), Some("FF".into()), Arc::clone(&cancel)),
        Err(FfiError::KeygenReservedPrefix { .. })
    ));

    let generated =
        mc1_ffi::generate_vanity_keypair(seed, Some("A".into()), cancel).expect("valid prefix A");
    assert_eq!(generated.public_key.0[0] >> 4, 0x0A);
    assert!(validate_expanded_private_key(
        generated.expanded_private_key
    ));
    assert!(!validate_expanded_private_key(vec![0u8; 10]));

    let uuid1 = derive_device_uuid(generated.public_key);
    let uuid2 = derive_device_uuid(generated.public_key);
    assert_eq!(uuid1, uuid2);
    assert_eq!(uuid1, mc1_codecs::derive_device_id(&generated.public_key));

    let secret = hashtag_channel_secret("#mesh".into());
    assert_eq!(secret.len(), 16);
    assert_eq!(secret, meshcore::hashtag_channel_secret("#mesh").to_vec());

    let bws = standard_lora_bandwidths_hz();
    assert!(!bws.is_empty());
    assert_eq!(nearest_lora_bandwidth_hz(62_400), 62_500);
    assert_eq!(format_lora_bandwidth_khz(62_500), "62.5");
    assert_eq!(group_text_rx_log_frame_byte_count(10, false, 2), 26);
    assert_eq!(group_text_rx_log_frame_byte_count(10, true, 2), 30);
}

// ---------------------------------------------------------------------------
// 3. Single-Source Codecs
// ---------------------------------------------------------------------------

#[test]
fn quick_reply_codec_edge_cases_and_locale_units() {
    assert_eq!(
        measurement_system_for_locale("en-GB".into()),
        MeasurementSystem::Metric
    );
    assert_eq!(
        measurement_system_for_locale("en-US".into()),
        MeasurementSystem::Imperial
    );
    assert_eq!(all_quick_reply_tokens().len(), 20);

    let fmt = QuickReplyPathFormat {
        separator: QuickReplyCodecPathSeparator::Comma,
        uppercase_hex: true,
        zero_hop_style: QuickReplyCodecZeroHopStyle::Direct,
    };
    let snr_tpl = QuickReplyTemplate {
        id: "snr".into(),
        kind: QuickReplyCodecTemplateKind::MessageReply,
        segments: vec![QuickReplySegment::Token {
            value: QuickReplyCodecToken::Snr,
        }],
    };

    for bad in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY] {
        let mut ctx = sample_quick_reply_context(
            QuickReplyCodecTemplateKind::MessageReply,
            0,
            MeasurementSystem::Metric,
        );
        ctx.snr = Some(bad);
        assert_eq!(
            resolve_quick_reply_detailed(snr_tpl.clone(), ctx, fmt),
            QuickReplyResolution::Unavailable {
                missing_token: Some(QuickReplyCodecToken::Snr),
            }
        );
    }

    let mut ctx = sample_quick_reply_context(
        QuickReplyCodecTemplateKind::MessageReply,
        0,
        MeasurementSystem::Metric,
    );
    ctx.snr = Some(0.05);
    assert_eq!(
        resolve_quick_reply_detailed(snr_tpl.clone(), ctx.clone(), fmt),
        QuickReplyResolution::Resolved {
            text: "+0.1 dB".into(),
        }
    );
    ctx.snr = Some(-0.0);
    assert_eq!(
        resolve_quick_reply_detailed(snr_tpl, ctx, fmt),
        QuickReplyResolution::Resolved {
            text: "0.0 dB".into(),
        }
    );

    let alt_tpl = QuickReplyTemplate {
        id: "alt".into(),
        kind: QuickReplyCodecTemplateKind::QuickMessage,
        segments: vec![QuickReplySegment::Token {
            value: QuickReplyCodecToken::Altitude,
        }],
    };
    let mut metric_ctx = sample_quick_reply_context(
        QuickReplyCodecTemplateKind::QuickMessage,
        0,
        MeasurementSystem::Metric,
    );
    metric_ctx.altitude_meters = Some(100.0);
    let metric_out = resolve_quick_reply_detailed(alt_tpl.clone(), metric_ctx, fmt);
    assert!(
        matches!(metric_out, QuickReplyResolution::Resolved { ref text } if text.ends_with(" m")),
        "expected metric altitude, got {metric_out:?}"
    );
    let mut imp_ctx = sample_quick_reply_context(
        QuickReplyCodecTemplateKind::QuickMessage,
        0,
        MeasurementSystem::Imperial,
    );
    imp_ctx.altitude_meters = Some(100.0);
    let imp_out = resolve_quick_reply_detailed(alt_tpl, imp_ctx, fmt);
    assert!(
        matches!(imp_out, QuickReplyResolution::Resolved { ref text } if text.ends_with(" ft")),
        "expected imperial altitude, got {imp_out:?}"
    );
}

#[test]
fn path_encoding_edit_logic_and_trace_hash_modes() {
    assert_eq!(encode_path_len(3, 30), Some(0x95));
    assert!(matches!(
        try_encode_path_len(3, 30),
        Err(PathEncodingError::TooManyHops {
            hash_size: 3,
            hop_count: 30,
            max_hops: 21
        })
    ));
    let decoded = decode_path_len(0x95).expect("decode 0x95");
    assert_eq!(decoded.hash_size, 3);
    assert_eq!(decoded.hop_count, 21);

    let h1 = normalize_editable_hop(
        EditablePathHop {
            hash_bytes: vec![0xAB, 0xCD, 0xEF],
            public_key: None,
            resolved_name: None,
        },
        2,
    )
    .expect("norm");
    assert_eq!(h1.hash_bytes, vec![0xAB, 0xCD]);

    let parsed = parse_editable_hex_hops("0102, 0304".into(), 2).expect("parse hex");
    assert_eq!(parsed.len(), 2);
    let inserted = insert_editable_hop(
        parsed,
        1,
        EditablePathHop {
            hash_bytes: vec![0xAA, 0xBB],
            public_key: None,
            resolved_name: Some("Mid".into()),
        },
    )
    .expect("insert");
    let moved = move_editable_hop(inserted, 0, 2).expect("move");
    let reversed = reverse_editable_hops(moved);
    let removed = remove_editable_hop(reversed, 1).expect("remove");
    assert_eq!(removed.len(), 2);
    assert_eq!(
        validate_editable_path_save(removed.clone(), 3, 2).expect("validate"),
        Some(PathSaveRejection::HopResizeRequired)
    );
    assert!(
        validate_editable_path_save(removed.clone(), 2, 1)
            .expect("validate")
            .is_some_and(|r| matches!(r, PathSaveRejection::TooManyHops { max_hop_count: 1 }))
    );
    let encoded = encode_editable_path(removed, 2).expect("encode");
    assert_eq!(encoded.path.len(), 4);

    assert_eq!(
        inferred_trace_hash_width("a1b2,c3d4".into()),
        Some(TraceHashWidth::TwoByte)
    );
    let trace = parse_trace_hex_path("a1b2,c3d4".into(), TraceHashWidth::TwoByte).expect("trace");
    assert_eq!(
        format_trace_hex_path(trace, TraceHashWidth::TwoByte, true),
        "A1B2,C3D4"
    );
}

#[test]
fn channel_message_ocv_maidenhead_and_mecp_12_locale_codecs() {
    // ChannelMessageFormat: preserves leading/trailing \n in multiline body while trimming spaces/tabs.
    let parsed = parse_channel_message("Alice:  \nline1\nline2\n  \t".into()).expect("parse");
    assert_eq!(parsed.sender_name, "Alice");
    assert_eq!(parsed.message_text, "\nline1\nline2\n");
    let orig = extract_channel_message_original_fields("Bob: hi there".into());
    assert_eq!(orig.sender.as_deref(), Some("Bob"));
    assert_eq!(orig.body, "hi there");

    // OCV & Battery
    let presets = all_ocv_preset_infos();
    assert_eq!(presets.len(), 21);
    let li_ion = ocv_preset_info(OcvPreset::LiIon);
    assert_eq!(
        ocv_preset_for_manufacturer("Seeed Tracker T1000-e".into()),
        Some(OcvPreset::TrackerT1000E)
    );
    let pct = ocv_voltage_to_percent(3_900, li_ion.ocv_millivolts.clone());
    assert!((50..=90).contains(&pct));
    assert_eq!(
        estimate_battery_percent(3_900, li_ion.ocv_millivolts.clone()),
        pct
    );
    let encoded = encode_custom_ocv_array(li_ion.ocv_millivolts.clone());
    assert_eq!(
        parse_custom_ocv_array(encoded),
        Some(li_ion.ocv_millivolts.clone())
    );
    let mut bad_curve = li_ion.ocv_millivolts;
    bad_curve[0] = 500;
    assert!(matches!(
        validate_ocv_curve(bad_curve),
        Some(OcvCurveValidationError::OutOfRange { .. })
    ));
    let policy = LowBatteryAlertPolicy { threshold: 20 };
    let eval1 = evaluate_low_battery_alerts(18, vec![], policy);
    assert_eq!(eval1.newly_crossed, vec![20]);
    let eval2 = evaluate_low_battery_alerts(21, vec![20], policy);
    assert_eq!(eval2.remaining_notified, vec![20]);
    assert!(eval2.newly_crossed.is_empty());
    let eval3 = evaluate_low_battery_alerts(25, vec![20], policy);
    assert!(eval3.remaining_notified.is_empty());
    assert_eq!(mc1_ffi::codecs::battery_tier(100), BatteryTier::Full);

    // MaidenheadLocator
    let loc = encode_maidenhead(37.7749, -122.4194, MaidenheadPrecision::Subsquare)
        .expect("encode maidenhead");
    assert_eq!(loc, "CM87ss");
    let bounds = decode_maidenhead(loc).expect("decode maidenhead");
    assert!(bounds.south < 37.7749 && 37.7749 < bounds.north);
    assert!(bounds.west < -122.4194 && -122.4194 < bounds.east);
    let grid = build_maidenhead_grid(37.0, 38.0, -123.0, -122.0, 10.0, 10.0).expect("grid");
    assert!(!grid.lines.is_empty());

    // 12-Locale MECPCatalog
    let locales = mecp_supported_locales();
    assert_eq!(locales.len(), 12);
    assert!(locales.iter().any(|l| l.stem == "ko"));
    assert_eq!(mecp_normalize_locale("zh-Hans".into()), "zh-cn");

    let ko_lines = mecp_render_lines("MECP/1/R03 15".into(), "ko".into()).expect("ko R03");
    assert!(!ko_lines.is_empty());
    assert!(
        ko_lines.iter().any(|l| l.contains("15")),
        "got {ko_lines:?}"
    );
    let ko_shelter = mecp_render_lines("MECP/1/H07 3".into(), "ko".into()).expect("ko H07");
    assert!(
        ko_shelter.iter().any(|l| l.contains("3")),
        "got {ko_shelter:?}"
    );
    let ko_display = mecp_display_text("MECP/1/R03 15".into(), "ko".into());
    assert!(ko_display.contains("15"), "got {ko_display}");
    let ko_search =
        mecp_searchable_text_localized("MECP/1/R03 15".into(), "ko".into()).expect("ko search");
    assert!(ko_search.contains("15"), "got {ko_search}");

    for slavic in ["ru", "uk", "pl"] {
        let one = mecp_render_lines("MECP/1/H07 1".into(), slavic.into()).expect("slavic 1");
        let many = mecp_render_lines("MECP/1/H07 5".into(), slavic.into()).expect("slavic 5");
        assert_ne!(one, many, "expected plural distinction for {slavic}");
    }
}

// ---------------------------------------------------------------------------
// 4. Coarse Atomic 2.0 Surface: Snapshot, Returning DTOs, Batch Remove,
//    Atomic Clear, Structured Search Before LIMIT, Window Paging & Overflow
// ---------------------------------------------------------------------------

#[test]
fn v2_snapshot_returning_dtos_remove_contacts_and_atomic_clear() {
    let env = TestEnv::open();
    let r = env.connect(id(0xD1), pk(0xD1), "V2Radio", 4);
    env.add_contact(
        pk(0xD2),
        ContactType::Chat,
        "Alice",
        vec![0x11],
        2_000,
        UNIX + 10,
    );
    env.add_contact(
        pk(0xD3),
        ContactType::Chat,
        "Bob",
        vec![0x12],
        2_010,
        UNIX + 11,
    );
    let alice = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: pk(0xD2).to_vec(),
        })
        .unwrap()
        .unwrap();
    let bob = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: pk(0xD3).to_vec(),
        })
        .unwrap()
        .unwrap();
    let pub_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ByIndex {
            radio_id: r.radio_id,
            index: 0,
        })
        .unwrap()
        .unwrap();
    let room_mid = login_room(
        &env,
        r.generation,
        pk(0xD4),
        "V2Room",
        "pw",
        3_000,
        UNIX + 20,
    );

    // Inbound DM with mention, channel message, room post, and outgoing returning DM/channel sends.
    env.rt
        .inbound_frame(
            r.generation,
            common::frames::contact_message_frame(
                pk(0xD2)[..6].try_into().unwrap(),
                0,
                0,
                UNIX + 30,
                None,
                "Hey @V2Radio dm-in",
            ),
            clk(3_100, UNIX + 30),
        )
        .unwrap();
    env.rt
        .inbound_frame(
            r.generation,
            common::frames::channel_message_frame(0, 0, 0, UNIX + 31, "Alice: ch-in @V2Radio"),
            clk(3_110, UNIX + 31),
        )
        .unwrap();
    env.rt
        .inbound_frame(
            r.generation,
            common::frames::contact_message_frame(
                pk(0xD4)[..6].try_into().unwrap(),
                0,
                0x02,
                UNIX + 32,
                Some([0xDE, 0xAD, 0xBE, 0xEF]),
                "room-in",
            ),
            clk(3_120, UNIX + 32),
        )
        .unwrap();

    let dm_out = env
        .rt
        .send_direct_message_returning(
            id(0xE1),
            ContactId(alice.id),
            "dm-out".into(),
            0,
            None,
            false,
            false,
            clk(3_200, UNIX + 33),
        )
        .expect("send_direct_message_returning");
    assert_eq!(dm_out.id, id(0xE1));
    assert_eq!(dm_out.created_at_ms, i64::from(UNIX + 33) * 1_000);
    assert!(dm_out.sort_date_ms > 0);

    let ch_out = env
        .rt
        .send_channel_message_returning(
            id(0xE2),
            ChannelId(pub_ch.id),
            "ch-out".into(),
            0,
            false,
            true,
            clk(3_210, UNIX + 34),
        )
        .expect("send_channel_message_returning");
    assert_eq!(ch_out.id, id(0xE2));
    assert_eq!(ch_out.created_at_ms, i64::from(UNIX + 34) * 1_000);

    // Returning preference/local-field updates.
    let updated_contact = env
        .rt
        .update_contact_local_fields_returning(
            ContactId(alice.id),
            FfiStringPatch::Set {
                value: "Ali".into(),
            },
            None,
            Some(true),
            false,
            Some(true),
            Some(false),
            FfiOcvPatch::Unchanged,
            clk(3_220, UNIX + 35),
        )
        .unwrap()
        .expect("updated contact");
    assert_eq!(updated_contact.nickname.as_deref(), Some("Ali"));
    assert!(updated_contact.is_favorite && updated_contact.is_pinned);
    assert!(updated_contact.user_updated_at_ms > 0);

    let updated_ch = env
        .rt
        .update_channel_preferences_returning(
            ChannelId(pub_ch.id),
            Some(true),
            Some(1),
            Some(FloodScope::Unscoped),
        )
        .unwrap()
        .expect("updated channel");
    assert!(updated_ch.is_pinned);
    assert_eq!(updated_ch.notification_level, 1);
    assert_eq!(updated_ch.slot_indices, vec![0]);

    let updated_rm = env
        .rt
        .update_room_membership_preferences_returning(room_mid, Some(true), Some(2))
        .unwrap()
        .expect("updated room");
    assert!(updated_rm.is_pinned);
    assert_eq!(updated_rm.notification_level, 2);

    // Atomic conversation list snapshot.
    let snap = env
        .rt
        .fetch_conversation_list_snapshot(r.radio_id, None)
        .expect("snapshot");
    assert_eq!(snap.radio_id, r.radio_id);
    assert!(snap.contacts.iter().any(|c| c.id.0 == alice.id));
    assert!(
        snap.channels
            .iter()
            .any(|c| c.id.0 == pub_ch.id && c.slot_indices == vec![0])
    );
    assert!(snap.rooms.iter().any(|rm| rm.id == room_mid));
    assert_eq!(
        snap.previews.len(),
        snap.contacts.len() + snap.channels.len() + snap.rooms.len()
    );
    assert!(snap.previews.iter().any(|p| p.message.is_some()));
    assert!(snap.previews.iter().any(|p| p.room_message.is_some()));

    // Set unread reminders on all 3 conversations, then atomically clear each with 1 scoped invalidation.
    env.mutate_pure(PureStoreMutation::SetConversationReadState {
        kind: SearchConversationKind::Direct,
        id: alice.id,
        is_read: false,
    });
    env.mutate_pure(PureStoreMutation::SetConversationReadState {
        kind: SearchConversationKind::Channel,
        id: pub_ch.id,
        is_read: false,
    });
    env.mutate_pure(PureStoreMutation::SetConversationReadState {
        kind: SearchConversationKind::Room,
        id: room_mid,
        is_read: false,
    });

    env.clear();
    env.rt
        .clear_conversation(
            r.radio_id,
            FfiConversationTarget::Direct {
                contact_id: ContactId(alice.id),
            },
            Some(clk(3_300, UNIX + 40)),
        )
        .expect("clear dm");
    let dm_batch = env
        .obs
        .wait_batch(|b| {
            b.changed_conversations
                .contains(&FfiConversationKey::Direct {
                    radio_id: r.radio_id,
                    contact_id: alice.id,
                })
                && b.scoped_invalidations.iter().any(|s| {
                    s.radio_id == Some(r.radio_id)
                        && (s.dirty_scopes_bits & (DIRTY_MSG | DIRTY_CONTACT))
                            == (DIRTY_MSG | DIRTY_CONTACT)
                })
        })
        .expect("dm clear batch");
    assert!(!dm_batch.scoped_invalidations.is_empty());

    env.clear();
    env.rt
        .clear_conversation(
            r.radio_id,
            FfiConversationTarget::Channel {
                channel_id: ChannelId(pub_ch.id),
            },
            Some(clk(3_310, UNIX + 41)),
        )
        .expect("clear ch");
    assert!(
        env.obs
            .wait_batch(|b| {
                b.changed_conversations
                    .contains(&FfiConversationKey::Channel {
                        radio_id: r.radio_id,
                        channel_id: ChannelId(pub_ch.id),
                    })
                    && b.scoped_invalidations.iter().any(|s| {
                        s.radio_id == Some(r.radio_id)
                            && (s.dirty_scopes_bits & (DIRTY_MSG | DIRTY_CHAN))
                                == (DIRTY_MSG | DIRTY_CHAN)
                    })
            })
            .is_some()
    );

    env.clear();
    env.rt
        .clear_conversation(
            r.radio_id,
            FfiConversationTarget::Room {
                room_membership_id: room_mid,
            },
            Some(clk(3_320, UNIX + 42)),
        )
        .expect("clear room");
    assert!(
        env.obs
            .wait_batch(|b| {
                b.changed_conversations.contains(&FfiConversationKey::Room {
                    radio_id: r.radio_id,
                    room_membership_id: room_mid,
                }) && b.scoped_invalidations.iter().any(|s| {
                    s.radio_id == Some(r.radio_id) && (s.dirty_scopes_bits & DIRTY_ROOM) != 0
                })
            })
            .is_some()
    );

    let post_clear = env
        .rt
        .fetch_conversation_list_snapshot(r.radio_id, None)
        .unwrap();
    // Cleared DM has last_message_date_ms = NULL so it drops out of active conversation snapshot.
    assert!(post_clear.contacts.iter().all(|c| c.id.0 != alice.id));
    let cleared_alice = env
        .rt
        .fetch_contact(FfiContactQuery::ById {
            radio_id: Some(r.radio_id),
            contact_id: alice.id,
        })
        .unwrap()
        .expect("alice contact still exists");
    assert_eq!(cleared_alice.unread_count, 0);
    assert_eq!(cleared_alice.unread_mention_count, 0);
    assert!(!cleared_alice.has_unread_reminder);
    let cleared_ch = post_clear
        .channels
        .iter()
        .find(|c| c.id.0 == pub_ch.id)
        .unwrap();
    assert_eq!(cleared_ch.unread_count, 0);
    assert_eq!(cleared_ch.unread_mention_count, 0);
    assert!(!cleared_ch.has_unread_reminder);
    let cleared_rm = post_clear
        .rooms
        .iter()
        .find(|rm| rm.id == room_mid)
        .unwrap();
    assert_eq!(cleared_rm.unread_count, 0);
    assert!(!cleared_rm.has_unread_reminder);

    // Batch remove_contacts removes valid IDs and skips unknown IDs.
    let unknown_id = ContactId(id(0xFE));
    let removed = env
        .rt
        .remove_contacts(
            r.radio_id,
            vec![ContactId(alice.id), ContactId(bob.id), unknown_id],
        )
        .expect("remove_contacts");
    assert_eq!(removed.removed_ids.len(), 2);
    assert_eq!(removed.skipped_ids, vec![unknown_id]);
}

#[test]
fn structured_search_filters_before_limit_with_ko_mecp_and_keyset_pagination() {
    let env = TestEnv::open();
    let r = env.connect(id(0x51), pk(0x51), "SearchRadio", 4);
    let pub_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ByIndex {
            radio_id: r.radio_id,
            index: 0,
        })
        .unwrap()
        .unwrap();

    // Drift #7 regression: 4 older "beacon" hits from Alice, followed by 15 newer "beacon" hits from Bob.
    for i in 0..4u32 {
        env.rt
            .inbound_frame(
                r.generation,
                common::frames::channel_message_frame(
                    0,
                    0,
                    0,
                    UNIX + 100 + i,
                    &format!("Alice: beacon alpha {i}"),
                ),
                clk(4_000 + u64::from(i) * 10, UNIX + 100 + i),
            )
            .unwrap();
    }
    for i in 0..15u32 {
        env.rt
            .inbound_frame(
                r.generation,
                common::frames::channel_message_frame(
                    0,
                    0,
                    0,
                    UNIX + 200 + i,
                    &format!("Bob: beacon beta {i}"),
                ),
                clk(4_100 + u64::from(i) * 10, UNIX + 200 + i),
            )
            .unwrap();
    }
    // Korean MECP message for localized search.
    env.rt
        .inbound_frame(
            r.generation,
            common::frames::channel_message_frame(0, 0, 0, UNIX + 300, "Alice: MECP/1/R03 15"),
            clk(4_500, UNIX + 300),
        )
        .unwrap();

    // Query with limit=4 + sender_filter="Alice" must return all 4 older Alice hits on page 1!
    let alice_filter = FfiMessageSearchFilter {
        raw_query: "beacon".into(),
        sender_filter: Some("Alice".into()),
        ..Default::default()
    };
    let page = env
        .rt
        .search_conversation_page(
            r.radio_id,
            FfiConversationTarget::Channel {
                channel_id: ChannelId(pub_ch.id),
            },
            alice_filter.clone(),
            None,
            4,
            None,
        )
        .expect("search_conversation_page");
    assert_eq!(page.hits.len(), 4);
    assert!(page.hits.iter().all(|h| h.text.contains("alpha")));
    assert!(!page.has_more);

    let gpage = env
        .rt
        .search_global_messages_page(Some(r.radio_id), alice_filter, None, 4, None)
        .expect("search_global_messages_page");
    assert_eq!(gpage.hits.len(), 4);
    assert!(gpage.hits.iter().all(|h| h.text.contains("alpha")));

    // Multi-page keyset pagination across all 19 "beacon" hits with page size 5 -> no dupes, no gaps.
    let mut seen = BTreeSet::new();
    let mut cursor = None;
    let mut pages = 0usize;
    loop {
        let p = env
            .rt
            .search_conversation_page(
                r.radio_id,
                FfiConversationTarget::Channel {
                    channel_id: ChannelId(pub_ch.id),
                },
                FfiMessageSearchFilter {
                    raw_query: "beacon".into(),
                    ..Default::default()
                },
                cursor,
                5,
                None,
            )
            .expect("paged search");
        pages += 1;
        for h in &p.hits {
            assert!(seen.insert(h.id), "duplicate search hit");
        }
        if !p.has_more {
            break;
        }
        cursor = Some(p.next_cursor.expect("next_cursor when has_more"));
    }
    assert_eq!(seen.len(), 19);
    assert_eq!(pages, 4);

    // Localized Korean MECP search using rendered Korean ETA phrase token.
    let ko_term = mecp_display_text("MECP/1/R03 15".into(), "ko".into())
        .split_whitespace()
        .next()
        .unwrap()
        .to_owned();
    let ko_page = env
        .rt
        .search_global_messages_page(
            Some(r.radio_id),
            FfiMessageSearchFilter {
                raw_query: ko_term,
                locale: Some("ko".into()),
                has_mecp: true,
                scope: Some(FfiGlobalSearchScope {
                    include_direct: false,
                    include_channels: true,
                    include_rooms: false,
                }),
                ..Default::default()
            },
            None,
            10,
            None,
        )
        .expect("ko mecp search");
    assert_eq!(ko_page.hits.len(), 1);
    assert!(ko_page.hits[0].text.contains("MECP/1/R03 15"));
}

#[test]
fn message_window_and_room_window_cursor_and_offset_paging() {
    let env = TestEnv::open();
    let r = env.connect(id(0x61), pk(0x61), "PageRadio", 4);
    let pub_ch = env
        .rt
        .fetch_channel(FfiChannelQuery::ByIndex {
            radio_id: r.radio_id,
            index: 0,
        })
        .unwrap()
        .unwrap();
    let room_mid = login_room(
        &env,
        r.generation,
        pk(0x62),
        "PageRoom",
        "pw",
        3_000,
        UNIX + 10,
    );

    for i in 0..7u32 {
        env.rt
            .inbound_frame(
                r.generation,
                common::frames::channel_message_frame(
                    0,
                    0,
                    0,
                    UNIX + 50 + i,
                    &format!("Alice: ch-{i}"),
                ),
                clk(3_100 + u64::from(i) * 10, UNIX + 50 + i),
            )
            .unwrap();
        env.rt
            .inbound_frame(
                r.generation,
                common::frames::contact_message_frame(
                    pk(0x62)[..6].try_into().unwrap(),
                    0,
                    0x02,
                    UNIX + 60 + i,
                    Some([1, 2, 3, i as u8]),
                    &format!("rm-{i}"),
                ),
                clk(3_200 + u64::from(i) * 10, UNIX + 60 + i),
            )
            .unwrap();
    }

    let ch_key = FfiConversationKey::Channel {
        radio_id: r.radio_id,
        channel_id: ChannelId(pub_ch.id),
    };
    let p1 = env
        .rt
        .fetch_message_window_page(ch_key, FfiMessagePageDirection::Before, None, 0, 3, None)
        .expect("ch page 1");
    assert_eq!(p1.messages.len(), 3);
    assert!(p1.has_more);
    let p2 = env
        .rt
        .fetch_message_window_page(
            ch_key,
            FfiMessagePageDirection::Before,
            p1.oldest_cursor,
            0,
            3,
            None,
        )
        .expect("ch page 2");
    assert_eq!(p2.messages.len(), 3);
    assert!(p2.has_more);
    let after = env
        .rt
        .fetch_message_window_page(
            ch_key,
            FfiMessagePageDirection::After,
            p2.newest_cursor,
            0,
            3,
            None,
        )
        .expect("ch after");
    assert_eq!(after.messages.len(), 3);
    let off = env
        .rt
        .fetch_message_window_page(ch_key, FfiMessagePageDirection::Before, None, 3, 2, None)
        .expect("ch offset");
    assert_eq!(off.messages.len(), 2);
    assert!(off.has_more);

    let rp1 = env
        .rt
        .fetch_room_message_window_page(
            r.radio_id,
            room_mid,
            FfiMessagePageDirection::Before,
            None,
            0,
            3,
            None,
        )
        .expect("room page 1");
    assert_eq!(rp1.messages.len(), 3);
    assert!(rp1.has_more);
    let rp2 = env
        .rt
        .fetch_room_message_window_page(
            r.radio_id,
            room_mid,
            FfiMessagePageDirection::Before,
            rp1.oldest_cursor,
            0,
            3,
            None,
        )
        .expect("room page 2");
    assert_eq!(rp2.messages.len(), 3);
    let r_after = env
        .rt
        .fetch_room_message_window_page(
            r.radio_id,
            room_mid,
            FfiMessagePageDirection::After,
            rp2.newest_cursor,
            0,
            3,
            None,
        )
        .expect("room after");
    assert_eq!(r_after.messages.len(), 3);
    let r_off = env
        .rt
        .fetch_room_message_window_page(
            r.radio_id,
            room_mid,
            FfiMessagePageDirection::Before,
            None,
            4,
            3,
            None,
        )
        .expect("room offset");
    assert_eq!(r_off.messages.len(), 3);
    assert!(!r_off.has_more);

    // Passing a room key to fetch_message_window_page fails clearly.
    assert!(matches!(
        env.rt.fetch_message_window_page(
            FfiConversationKey::Room {
                radio_id: r.radio_id,
                room_membership_id: room_mid,
            },
            FfiMessagePageDirection::Before,
            None,
            0,
            3,
            None,
        ),
        Err(FfiError::InvalidArgument { .. })
    ));

    // Verify room membership query still sees the room.
    assert_eq!(
        env.rt
            .fetch_room_memberships(FfiRoomMembershipQuery::ById {
                room_membership_id: room_mid,
            })
            .unwrap()
            .len(),
        1
    );
}

#[test]
fn control_lane_overflow_reports_exact_dropped_scope_not_all_bits() {
    let env = TestEnv::open();
    let r = env.connect(id(0x71), pk(0x71), "OverflowRadio", 4);
    env.clear();

    // Pause observer so >512 InboundMessageCommitted control-lane events accumulate and overflow.
    env.obs.pause();
    let total = 530u32;
    for i in 0..total {
        env.rt
            .inbound_frame(
                r.generation,
                common::frames::channel_message_frame(
                    0,
                    0,
                    0,
                    UNIX + 500 + i,
                    &format!("Alice: flood-{i}"),
                ),
                clk(8_000 + u64::from(i) * 2, UNIX + 500 + i),
            )
            .unwrap();
    }
    assert!(env.obs.wait_paused(), "observer never blocked");
    // Give engine worker time to flush all 530 channel messages into the dispatcher queue.
    let _ = env
        .rt
        .fetch_conversation_list_snapshot(r.radio_id, None)
        .unwrap();
    env.obs.resume();

    let overflow_batch = env
        .obs
        .wait_batch(|b| b.dropped_dirty_scopes_bits != 0)
        .expect("expected dropped_dirty_scopes_bits on control-lane overflow");
    assert_ne!(
        overflow_batch.dropped_dirty_scopes_bits,
        u8::MAX,
        "overflow must report exact dropped event scope, not 0xFF"
    );
    assert_eq!(
        overflow_batch.dropped_dirty_scopes_bits,
        DIRTY_MSG | DIRTY_CHAN
    );
}
