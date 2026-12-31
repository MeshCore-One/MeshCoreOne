mod common;

use common::*;
use mc1_app::{
    ConfigSections, LoginPasswordPersistence, LoginPasswordSource, OpError, SecretString,
    WriteOutcome,
};
use mc1_codecs::{PublicKey, RadioId, Seed32};
use mc1_ffi::error::FfiError;
use mc1_ffi::events::*;
use mc1_ffi::generate_vanity_keypair;
use mc1_ffi::logging::RedactingLayer;
use mc1_ffi::mutations::PureStoreMutation;
use mc1_ffi::observer::{FfiEventBatch, Mc1EventObserver};
use mc1_ffi::ops::*;
use mc1_ffi::queries::{FfiContactListFilter, FfiContactQuery, FfiGlobalSearchScope};
use mc1_ffi::runtime::{FfiCancelToken, Mc1Runtime};
use meshcore::{CommandCode, ContactType, ResponseCode};
use std::collections::VecDeque;
use std::future::Future;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Barrier, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

fn id_sections() -> ConfigSections {
    ConfigSections {
        node_identity: true,
        radio_settings: false,
        position_settings: false,
        other_settings: false,
        channels: false,
        contacts: false,
    }
}

fn login_target(
    key: PublicKey,
    role: u8,
    name: &str,
    pw: &str,
    pers: LoginPasswordPersistence,
) -> FfiRemoteLoginTarget {
    FfiRemoteLoginTarget::Node {
        public_key: key,
        role,
        name: name.into(),
        password: LoginPasswordSource::Explicit(SecretString::new(pw)),
        password_persistence: pers,
        require_admin: true,
        is_background: false,
        use_flood_override: false,
    }
}

#[test]
fn observer_backpressure_coalesces_data_preserves_control_and_closes_without_deadlock() {
    let env = TestEnv::open();
    let r = env.connect([1; 16], [0xAA; 32], "Alpha", 4);
    env.clear();
    env.obs.pause();
    env.mutate_pure(PureStoreMutation::ClearRxLogEntries {
        radio_id: r.radio_id,
    });
    assert!(env.obs.wait_paused());
    for _ in 0..300u64 {
        env.mutate_pure(PureStoreMutation::ClearRxLogEntries {
            radio_id: r.radio_id,
        });
    }
    let _bat = env.spawn_op(|rt| async move { rt.get_battery(clk(2_500, UNIX + 3)).await });
    env.obs.resume();
    assert!(
        env.obs
            .wait_transport(|e| matches!(e, TransportDirective::SendFrame { .. }))
            .is_some()
    );
    assert!(env.has_dirty(|s| s & DIRTY_RX != 0));
    env.rt.shutdown();
}

#[test]
fn handle_device_locked_cancels_secret_ops_once_and_recovers_on_unlock() {
    let env = TestEnv::open();
    let r = env.connect([2; 16], [0xBB; 32], "Beta", 4);
    env.clear();

    let apk = [0x91; 32];
    env.add_contact(apk, ContactType::Chat, "Alice", vec![], 2_500, UNIX + 5);
    let alice = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: apk.to_vec(),
        })
        .unwrap()
        .unwrap();
    env.clear();

    let pwd_h = env.spawn_op(|rt| async move {
        rt.run_radio_cli_command("get wifi.pwd".into(), clk(3_020, UNIX + 10), None)
            .await
    });
    let (g1, w1, _) = env.wait_send(None);
    env.obs.drain_transport();
    let exp_h = env.spawn_op(|rt| async move {
        rt.export_node_config(id_sections(), clk(3_025, UNIX + 10), None)
            .await
    });
    let alice_id = alice.id;

    env.rt.handle_device_locked(3_030, UNIX + 11).unwrap();
    assert!(matches!(pwd_h.join().unwrap(), Err(FfiError::DeviceLocked)));
    assert!(matches!(exp_h.join().unwrap(), Err(FfiError::DeviceLocked)));

    assert!(matches!(
        block_on(env.rt.login_remote(
            login_target(
                pubkey(0x33),
                2,
                "Repeater",
                "topsecret",
                LoginPasswordPersistence::StoreOrDelete { remember: true }
            ),
            None,
            clk(3_040, UNIX + 12),
            None,
        )),
        Err(FfiError::DeviceLocked)
    ));
    assert!(matches!(
        block_on(env.rt.read_radio_wifi_credentials(clk(3_040, UNIX + 12))),
        Err(FfiError::DeviceLocked)
    ));
    assert!(matches!(
        block_on(env.rt.apply_radio_write(
            FfiRadioWrite::SaveWiFiCredentials {
                ssid: Some("MeshNet".into()),
                password: Some(SecretString::new("newpass")),
            },
            clk(3_040, UNIX + 12),
        )),
        Err(FfiError::DeviceLocked)
    ));
    assert!(matches!(
        block_on(
            env.rt
                .export_node_config(id_sections(), clk(3_040, UNIX + 12), None)
        ),
        Err(FfiError::DeviceLocked)
    ));
    assert!(matches!(
        block_on(env.rt.send_remote_cli(
            FfiCliTarget::Contact {
                contact_id: alice_id,
            },
            "set ro.password pw".into(),
            None,
            clk(3_040, UNIX + 12),
            None,
        )),
        Err(FfiError::DeviceLocked)
    ));

    env.rt.handle_device_locked(3_045, UNIX + 12).unwrap();
    assert!(
        env.obs
            .wait_deadline_update(|d| d != FfiDeadlineUpdate::Unchanged)
            .is_some()
    );
    let cancels: Vec<(u64, u64)> = env
        .obs
        .drain_transport()
        .into_iter()
        .filter_map(|e| match e {
            TransportDirective::CancelWrite {
                generation,
                write_id,
            } => Some((generation.0, write_id.0)),
            _ => None,
        })
        .collect();
    assert!(cancels.contains(&(g1, w1)));
    let unique: std::collections::BTreeSet<_> = cancels.iter().copied().collect();
    assert_eq!(cancels.len(), unique.len(), "duplicate CancelWrite emitted");
    for (g, w) in cancels {
        env.rt
            .write_completed(
                g,
                w,
                WriteOutcome::CancelledBeforeSubmit,
                clk(3_046, UNIX + 12),
            )
            .unwrap();
    }

    let kc = FfiCancelToken::new();
    kc.cancel();
    assert!(matches!(
        generate_vanity_keypair(Seed32::new(pk(0x77)), Some("DEAD".into()), kc),
        Err(FfiError::Cancelled)
    ));

    env.rt.notify_protected_data_available();
    env.clear();
    let g = meshcore::generate_identity_seeded(&[0x63; 32], None, None).unwrap();
    env.rt
        .import_identity_key(
            g.expanded_private_key.as_bytes().to_vec(),
            clk(8_060, UNIX + 14),
        )
        .unwrap();
    env.rt.handle_device_locked(8_070, UNIX + 14).unwrap();
    assert!(
        env.obs
            .wait_transport(|e| matches!(e, TransportDirective::TransportClose { .. }))
            .is_some()
    );
    assert!(env.has_ev(|e| matches!(
        e,
        PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected { .. })
    )));
    assert_eq!(
        env.rt
            .prepare_for_background(500, 8_080, UNIX + 14)
            .unwrap()
            .busy,
        0
    );

    env.rt.notify_protected_data_available();
    let r2 = env.connect([2; 16], [0xBB; 32], "Beta", 4);
    assert!(r2.generation > r.generation && r2.radio_id == r.radio_id);
    let wifi_h = env
        .spawn_op(|rt| async move { rt.read_radio_wifi_credentials(clk(8_500, UNIX + 20)).await });
    let _ = env
        .obs
        .wait_transport(|e| matches!(e, TransportDirective::SendFrame { .. }));
    env.rt.shutdown();
    let _ = wifi_h.join().unwrap();
}

#[test]
fn four_slot_ro_pool_and_prepare_for_background_cancel_search_and_checkpoint() {
    let env = TestEnv::open();
    let r = env.connect([3; 16], [0xCC; 32], "Gamma", 4);
    let scope = FfiGlobalSearchScope {
        include_direct: true,
        include_channels: true,
        include_rooms: true,
    };
    let bar = Arc::new(Barrier::new(4));
    let hs: Vec<_> = (0..3)
        .map(|i| {
            let (rt, rid, b) = (Arc::clone(&env.rt), r.radio_id, Arc::clone(&bar));
            thread::spawn(move || {
                b.wait();
                if i == 0 {
                    let _ = rt.fetch_devices().unwrap();
                } else if i == 1 {
                    let _ = rt.fetch_contacts(rid, FfiContactListFilter::All).unwrap();
                } else {
                    let _ = rt
                        .search_global_messages_page(
                            Some(rid),
                            mc1_ffi::v2_types::FfiMessageSearchFilter {
                                raw_query: "hello".into(),
                                scope: Some(scope),
                                ..Default::default()
                            },
                            None,
                            50,
                            Some(FfiCancelToken::new()),
                        )
                        .unwrap();
                }
            })
        })
        .collect();
    bar.wait();
    env.rt.tick(clk(4_000, UNIX + 30)).unwrap();
    for h in hs {
        h.join().unwrap();
    }
    assert_eq!(
        env.rt
            .prepare_for_background(500, 4_100, UNIX + 31)
            .unwrap()
            .busy,
        0
    );
    let c = FfiCancelToken::new();
    c.cancel();
    assert!(matches!(
        env.rt.search_global_messages_page(
            Some(r.radio_id),
            mc1_ffi::v2_types::FfiMessageSearchFilter {
                raw_query: "hello".into(),
                scope: Some(scope),
                ..Default::default()
            },
            None,
            50,
            Some(c),
        ),
        Err(FfiError::Cancelled)
    ));
    env.rt.shutdown();
}

#[test]
fn observer_panic_is_caught_and_dispatcher_keeps_delivering() {
    struct PanicOnce(AtomicUsize, Mutex<Vec<u8>>, Condvar);
    impl Mc1EventObserver for PanicOnce {
        fn on_events(&self, b: FfiEventBatch) {
            if self.0.fetch_add(1, Ordering::AcqRel) == 0 {
                panic!("simulated fault");
            }
            self.1.lock().unwrap().push(b.union_dirty_scopes_bits());
            self.2.notify_all();
        }
    }
    let (_tmp, db, st) = temp_paths();
    let obs = Arc::new(PanicOnce(
        AtomicUsize::new(0),
        Mutex::new(vec![]),
        Condvar::new(),
    ));
    let rt =
        Mc1Runtime::open(db, st, Arc::clone(&obs) as _, TestSecretStore::new(), false).unwrap();
    rt.apply_pure_store_mutation(PureStoreMutation::ClearRxLogEntries {
        radio_id: rid(0x11),
    })
    .unwrap();
    let dl = Instant::now() + Duration::from_secs(2);
    while obs.0.load(Ordering::Acquire) == 0 && Instant::now() < dl {
        thread::yield_now();
    }
    assert_eq!(obs.0.load(Ordering::Acquire), 1);
    rt.apply_pure_store_mutation(PureStoreMutation::ClearRxLogEntries {
        radio_id: rid(0x11),
    })
    .unwrap();
    let mut g = obs.1.lock().unwrap();
    let dl = Instant::now() + Duration::from_secs(2);
    while g.is_empty() {
        let Some(rem) = dl.checked_duration_since(Instant::now()) else {
            break;
        };
        g = obs.2.wait_timeout(g, rem).unwrap().0;
    }
    assert!(g.iter().any(|&bits| (bits & DIRTY_RX) != 0));
    drop(g);
    rt.shutdown();
}

#[test]
fn event_batch_isolates_transport_control_and_computes_dirty_scopes() {
    let env = TestEnv::open();
    assert!(
        env.connect([0x44; 16], [0x99; 32], "LaneNode", 4)
            .generation
            >= 1
    );
    let bs = env.obs.batches();
    assert!(!bs.is_empty());
    assert!(
        bs.iter()
            .flat_map(|b| &b.transport_control)
            .any(|e| matches!(e, TransportDirective::SendFrame { .. }))
    );
    assert!(
        bs.iter()
            .flat_map(|b| &b.events)
            .any(|e| matches!(e, PushEvent::SyncCompleted { .. }))
    );
    let want = DIRTY_DEV | DIRTY_MSG | DIRTY_CONTACT;
    assert!(
        bs.iter()
            .any(|b| b.union_dirty_scopes_bits() & want == want)
    );
    env.rt.shutdown();
}

#[test]
fn op_future_resolves_strictly_after_observer_dirty_scopes_and_progress_callbacks() {
    let env = TestEnv::open();
    let radio = env.connect([0x81; 16], [0x82; 32], "ProgressNode", 4);
    env.clear();
    let rpk = [0x83; 32];
    env.add_contact(
        rpk,
        ContactType::Repeater,
        "Rep83",
        vec![0x44],
        2_100,
        UNIX + 10,
    );
    env.secrets
        .insert(mc1_app::SecretScope::RemoteAdmin, rpk, "pw");

    struct RetryRecorder {
        retried: AtomicBool,
        order: Arc<Mutex<Vec<&'static str>>>,
    }
    impl FfiFloodRetryObserver for RetryRecorder {
        fn on_retrying_via_flood(&self) {
            self.order.lock().unwrap().push("flood_retry");
            self.retried.store(true, Ordering::Release);
        }
    }
    let order = Arc::new(Mutex::new(Vec::new()));
    let retried = Arc::new(RetryRecorder {
        retried: AtomicBool::new(false),
        order: Arc::clone(&order),
    });

    let mut login_fut = Box::pin(env.rt.login_remote(
        FfiRemoteLoginTarget::Node {
            public_key: PublicKey(rpk),
            role: mc1_store::store::rooms::REMOTE_NODE_ROLE_REPEATER,
            name: "Rep83".into(),
            password: LoginPasswordSource::StoredOrEmpty,
            password_persistence: LoginPasswordPersistence::PreserveStored,
            require_admin: true,
            is_background: false,
            use_flood_override: false,
        },
        Some(Arc::clone(&retried) as _),
        clk(2_110, UNIX + 10),
        None,
    ));
    let waker = std::task::Waker::noop();
    let mut cx = std::task::Context::from_waker(waker);
    assert!(login_fut.as_mut().poll(&mut cx).is_pending());

    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([1, 2, 3, 4], 6_000)],
        2_115,
        UNIX + 10,
    );
    let (mut now, mut got) = (2_115u64, None);
    for _ in 0..4 {
        now += 16_000;
        env.rt.tick(clk(now, UNIX + 25)).unwrap();
        let (g, w, b) = env.wait_send(None);
        if b.first() == Some(&CommandCode::GetContactByKey.as_byte()) {
            got = Some((g, w));
            break;
        }
        ack_and_reply(
            &env.rt,
            g,
            w,
            vec![msg_sent([1, 2, 3, 5], 6_000)],
            now + 5,
            UNIX + 25,
        );
    }
    let (gg, wg) = got.unwrap();
    let rc = meshcore::MeshContact {
        public_key: rpk,
        contact_type: ContactType::Repeater,
        flags: Default::default(),
        out_path: meshcore::MeshPath::direct(1, vec![0x44]).unwrap(),
        advertised_name: "Rep83".into(),
        last_advertisement_secs: UNIX + 5,
        latitude_e6: 0,
        longitude_e6: 0,
        last_modified_secs: UNIX + 5,
    };
    let cf = frames::contact_frame(&rc);
    ack_and_reply(&env.rt, gg, wg, vec![cf], now + 10, UNIX + 25);
    env.reply(
        Some(CommandCode::ResetPath),
        vec![ok_frame()],
        now + 15,
        UNIX + 25,
    );
    let dl = Instant::now() + Duration::from_secs(2);
    while !retried.retried.load(Ordering::Acquire) && Instant::now() < dl {
        thread::sleep(Duration::from_millis(10));
    }
    assert!(
        retried.retried.load(Ordering::Acquire),
        "positive witness: flood retry callback fired"
    );

    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([2, 3, 4, 5], 6_000)],
        now + 20,
        UNIX + 25,
    );
    env.clear();
    env.obs.pause();

    let mut login_ok = vec![ResponseCode::LoginSuccess.as_byte(), 1];
    login_ok.extend_from_slice(&rpk[..6]);
    env.rt
        .inbound_frame(radio.generation, login_ok, clk(now + 25, UNIX + 25))
        .unwrap();

    assert!(env.obs.wait_paused());
    thread::sleep(Duration::from_millis(30));
    assert!(
        login_fut.as_mut().poll(&mut cx).is_pending(),
        "OpFuture must not resolve while EventDispatcher has not delivered the step's observer batch"
    );

    env.obs.resume();
    let outcome = block_on(login_fut).expect("login succeeds after observer resumes");
    assert!(outcome.is_admin);
    assert_eq!(outcome.scope, mc1_app::SecretScope::RemoteAdmin);
    order.lock().unwrap().push("op_resolved");

    let batches = env.obs.batches();
    assert!(
        batches.iter().any(|b| {
            (b.union_dirty_scopes_bits() & DIRTY_ROOM) != 0
                && b.events.iter().any(|e| {
                    matches!(
                        e,
                        PushEvent::RemoteAdminTargetUpdated {
                            target_id,
                            is_connected: true,
                            ..
                        } if *target_id == outcome.id
                    )
                })
        }),
        "DirtyScopes::ROOMS and RemoteAdminTargetUpdated must already be delivered when OpFuture returns"
    );
    assert_eq!(*order.lock().unwrap(), vec!["flood_retry", "op_resolved"]);
    let targets = env
        .rt
        .fetch_remote_admin_targets(mc1_ffi::queries::FfiRemoteAdminTargetQuery::ByRadio {
            radio_id: radio.radio_id,
            connected_only: true,
        })
        .unwrap();
    assert_eq!(targets.len(), 1);
    assert_eq!(targets[0].target.id, outcome.id);
    assert!(targets[0].is_connected);
    assert!(
        env.rt
            .fetch_room_memberships(mc1_ffi::queries::FfiRoomMembershipQuery::ByRadio {
                radio_id: radio.radio_id,
                connected_only: false,
            })
            .unwrap()
            .is_empty()
    );
    env.rt.shutdown();
}

#[test]
fn mc1_log_redacts_unmarked_fields_including_numerics_and_preserves_public_and_tracing_messages() {
    use mc1_app::{log_redaction, mc1_log};
    use tracing::Level;
    use tracing_subscriber::prelude::*;

    let ring = Arc::new(Mutex::new(VecDeque::new()));
    let subscriber = tracing_subscriber::registry().with(RedactingLayer::new(Arc::clone(&ring)));
    tracing::subscriber::with_default(subscriber, || {
        let secret_pw = "hunter2-secret";
        let pub_tag = "node-alpha";
        let cmd = log_redaction::cli_command("set wifi.pwd supersecret");
        mc1_log!(
            Level::INFO,
            "radio login",
            pub node = %pub_tag,
            pub cli = %cmd,
            pub detail = "uri=meshcore://channel?name=ops&psk=leaked-psk wifi.password=leaked-wifi",
            password = %secret_pw,
            ble_pin = 654321_u64,
            lat = 37.7749_f64,
            offset = -42_i64,
            message = "secret-body",
            pub attempt = 3_u64,
            pub ok = true
        );
        static CALLSITE: tracing::callsite::DefaultCallsite =
            tracing::callsite::DefaultCallsite::new(&META);
        static META: tracing::Metadata<'static> = tracing::Metadata::new(
            "test_warn",
            "third_party",
            Level::WARN,
            None,
            None,
            None,
            tracing::field::FieldSet::new(
                &["message", "secret_num"],
                tracing::callsite::Identifier(&CALLSITE),
            ),
            tracing::metadata::Kind::EVENT,
        );
        let fields = META.fields();
        let msg = format_args!("standard warning message ro.password=leaked-msg");
        let secret_num = 999999_u64;
        let f_msg = fields.field("message").unwrap();
        let f_secret = fields.field("secret_num").unwrap();
        let values: [(&tracing::field::Field, Option<&dyn tracing::Value>); 2] =
            [(&f_msg, Some(&msg)), (&f_secret, Some(&secret_num))];
        let value_set = fields.value_set(&values);
        tracing::Event::dispatch(&META, &value_set);
    });
    let entries = ring.lock().expect("ring lock");
    assert_eq!(entries.len(), 2);
    let line = &entries[0];
    assert!(
        line.contains("[INFO]") && line.contains("radio login") && line.contains("node=node-alpha")
    );
    assert!(line.contains("cli=set wifi.pwd [REDACTED]") && line.contains("password=<private>"));
    assert!(line.contains(
        "detail=uri=meshcore://channel?name=ops&psk=[REDACTED] wifi.password=[REDACTED]"
    ));
    assert!(
        line.contains("ble_pin=<private>")
            && line.contains("lat=<private>")
            && line.contains("offset=<private>")
            && line.contains("message=<private>")
    );
    assert!(line.contains("attempt=3") && line.contains("ok=true"));
    assert!(
        !line.contains("hunter2-secret")
            && !line.contains("supersecret")
            && !line.contains("leaked-psk")
            && !line.contains("leaked-wifi")
            && !line.contains("654321")
            && !line.contains("37.7749")
            && !line.contains("-42")
            && !line.contains("secret-body")
    );
    let warn_line = &entries[1];
    assert!(
        warn_line.contains("[WARN]")
            && warn_line.contains("standard warning message ro.password=[REDACTED]")
    );
    assert!(
        warn_line.contains("secret_num=<private>")
            && !warn_line.contains("999999")
            && !warn_line.contains("leaked-msg")
    );
}

#[test]
fn clear_diagnostics_log_ring_scrubs_global_ring() {
    use mc1_app::mc1_log;
    use tracing::Level;

    mc1_ffi::init_logging();
    let env = TestEnv::open();
    mc1_log!(Level::WARN, "ring clear probe", pub tag = "probe-613");
    let before = mc1_ffi::diagnostics_log_snapshot();
    assert!(before.iter().any(|l| l.contains("[WARN]")
        && l.contains("ring clear probe")
        && l.contains("tag=probe-613")));
    env.rt.clear_diagnostics_log_ring();
    let after = mc1_ffi::diagnostics_log_snapshot();
    assert!(
        after.iter().all(|l| !l.contains("probe-613")),
        "expected ring to be cleared of pre-clear probe entries"
    );
    env.rt.shutdown();
}

#[test]
fn op_error_consolidates_overlapping_variants_onto_canonical_ffi_errors() {
    assert!(matches!(
        FfiError::from(OpError::DeviceLocked),
        FfiError::DeviceLocked
    ));
    assert!(matches!(
        FfiError::from(OpError::NotConnected),
        FfiError::NotConnected
    ));
    assert!(matches!(
        FfiError::from(OpError::Cancelled),
        FfiError::Cancelled
    ));
    assert!(matches!(
        FfiError::from(OpError::VirtualLocalCliNotAllowed),
        FfiError::VirtualLocalCliNotAllowed
    ));
    assert!(matches!(
        FfiError::from(mc1_store::StorageError::VirtualLocalCliNotAllowed),
        FfiError::VirtualLocalCliNotAllowed
    ));
    assert!(matches!(
        FfiError::from(OpError::StorageError("disk full".into())),
        FfiError::Storage { ref detail } if detail == "disk full"
    ));
    assert_eq!(
        FfiError::from(OpError::DeviceError { code: 7 }).to_string(),
        "operation failed: device error 7"
    );
}

#[test]
fn closed_runtime_rejects_queries_and_backup_operations() {
    let env = TestEnv::open();
    let rid = RadioId([0x55; 16]);
    let cancel = mc1_ffi::runtime::FfiCancelToken::new();
    assert!(env.rt.fetch_devices().is_ok());

    env.rt.shutdown();

    assert!(matches!(env.rt.fetch_devices(), Err(FfiError::Closed)));
    assert!(matches!(
        env.rt.fetch_contacts(rid, FfiContactListFilter::All),
        Err(FfiError::Closed)
    ));
    assert!(matches!(
        env.rt.search_global_messages_page(
            Some(rid),
            mc1_ffi::v2_types::FfiMessageSearchFilter {
                raw_query: "hi".into(),
                scope: Some(FfiGlobalSearchScope {
                    include_direct: true,
                    include_channels: true,
                    include_rooms: true,
                }),
                ..Default::default()
            },
            None,
            10,
            Some(Arc::clone(&cancel)),
        ),
        Err(FfiError::Closed)
    ));
    assert!(matches!(
        env.rt
            .prepare_channel_message(rid, "hi".into(), false, None),
        Err(FfiError::Closed)
    ));
    assert!(matches!(
        env.rt
            .stage_backup_from_path("/nonexistent.mc1backup".into(), cancel),
        Err(FfiError::Closed)
    ));
}

#[test]
fn secret_cli_commands_are_lock_gated_and_narrow_mesh_events_replace_broadcast() {
    use mc1_app::{SecretString, SettingsCommand};

    for cmd in [
        "get wifi.pwd",
        "set wifi.pwd secret",
        "get prv.key",
        "set pin 123456",
        "set password admin",
        "set bridge.secret s3cr3t",
    ] {
        assert!(
            SettingsCommand::RunRadioCli {
                command: SecretString::new(cmd),
            }
            .is_secret(),
            "expected secret classification for {cmd}"
        );
    }
    assert!(
        !SettingsCommand::RunRadioCli {
            command: SecretString::new("get name"),
        }
        .is_secret()
    );

    let env = TestEnv::open();
    let r = env.connect([0x88; 16], [0x89; 32], "SecretNode", 4);
    env.clear();

    let bat_frame = vec![ResponseCode::Battery.as_byte(), 0x10, 0x0E];
    env.rt
        .inbound_frame(r.generation, bat_frame, clk(3_000, UNIX + 20))
        .unwrap();
    assert!(matches!(
        env.wait_ev(|e| matches!(e, PushEvent::MeshBattery(_))),
        PushEvent::MeshBattery(info) if info.level_mv == 0x0E10
    ));

    env.rt.handle_device_locked(3_010, UNIX + 21).unwrap();
    for cmd in ["get prv.key", "set pin 123456", "set bridge.secret s"] {
        assert!(matches!(
            block_on(
                env.rt
                    .run_radio_cli_command(cmd.into(), clk(3_020, UNIX + 22), None)
            ),
            Err(FfiError::DeviceLocked)
        ));
    }
    env.rt.shutdown();
}

#[test]
fn secret_completion_queued_behind_paused_observer_redacts_on_device_lock() {
    let env = TestEnv::open();
    let r = env.connect([0x8A; 16], [0x8B; 32], "PausedSecretNode", 4);
    env.clear();

    let mut pwd_fut = Box::pin(env.rt.run_radio_cli_command(
        "get wifi.pwd".into(),
        clk(4_000, UNIX + 30),
        None,
    ));
    let waker = std::task::Waker::noop();
    let mut cx = std::task::Context::from_waker(waker);
    assert!(pwd_fut.as_mut().poll(&mut cx).is_pending());

    let (g1, write_id, frame1) = env.wait_send(None);
    env.rt
        .write_completed(g1, write_id, WriteOutcome::Acked, clk(4_005, UNIX + 30))
        .unwrap();

    env.obs.pause();
    let bat_frame = vec![ResponseCode::Battery.as_byte(), 0x10, 0x0E];
    env.rt
        .inbound_frame(r.generation, bat_frame, clk(4_010, UNIX + 30))
        .unwrap();
    assert!(env.obs.wait_paused());

    let mut cli_reply1 = vec![ResponseCode::CliReply.as_byte()];
    cli_reply1.extend_from_slice(&frame1[1..4]);
    cli_reply1.extend_from_slice(b"s3cr3t-wifi-pwd");
    env.rt
        .inbound_frame(r.generation, cli_reply1, clk(4_015, UNIX + 30))
        .unwrap();
    assert!(pwd_fut.as_mut().poll(&mut cx).is_pending());

    env.rt.handle_device_locked(4_020, UNIX + 31).unwrap();
    env.obs.resume();
    assert!(matches!(block_on(pwd_fut), Err(FfiError::DeviceLocked)));

    env.rt.notify_protected_data_available();
    env.clear();
    let mut unlocked_fut = Box::pin(env.rt.run_radio_cli_command(
        "get wifi.pwd".into(),
        clk(4_030, UNIX + 32),
        None,
    ));
    assert!(unlocked_fut.as_mut().poll(&mut cx).is_pending());
    let (g2, w2, frame2) = env.wait_send(None);
    let mut cli_reply2 = vec![ResponseCode::CliReply.as_byte()];
    cli_reply2.extend_from_slice(&frame2[1..4]);
    cli_reply2.extend_from_slice(b"s3cr3t-wifi-pwd");
    ack_and_reply(&env.rt, g2, w2, vec![cli_reply2], 4_035, UNIX + 32);
    assert_eq!(block_on(unlocked_fut).unwrap(), "s3cr3t-wifi-pwd");

    env.rt.shutdown();
}

#[test]
fn shutdown_drains_readers_and_releases_store_while_arc_retained() {
    let env = TestEnv::open();
    let _r = env.connect([0x71; 16], [0x72; 32], "RetainedNode", 4);
    let old = Arc::clone(&env.rt);
    assert_eq!(old.fetch_devices().unwrap().len(), 1);
    assert!(matches!(
        open_rt(env.db.clone(), env.st.clone(), TestObserver::new()),
        Err(FfiError::InvalidState { .. })
    ));
    #[cfg(feature = "apple-swiftdata-migration")]
    assert!(matches!(
        mc1_ffi::migration::FfiLocalMigrationWriter::create(
            env.db.clone(),
            env.st.clone(),
            f64::from(UNIX),
        ),
        Err(FfiError::InvalidState { .. })
    ));

    let barrier = Arc::new(Barrier::new(2));
    let b2 = Arc::clone(&barrier);
    let old_reader = Arc::clone(&old);
    let reader = thread::spawn(move || {
        b2.wait();
        old_reader.fetch_devices()
    });
    barrier.wait();
    old.shutdown();
    match reader.join().unwrap() {
        Ok(rows) => assert_eq!(rows.len(), 1),
        Err(FfiError::Closed) => {}
        Err(other) => panic!("unexpected reader error during shutdown: {other:?}"),
    }
    assert!(Arc::strong_count(&old) >= 2);

    #[cfg(feature = "apple-swiftdata-migration")]
    {
        let writer = mc1_ffi::migration::FfiLocalMigrationWriter::create(
            env.db.clone(),
            env.st.clone(),
            f64::from(UNIX + 1),
        )
        .expect("writer opens immediately after shutdown while old Arc is alive");
        writer.abort();
    }

    let reopened = open_rt(env.db.clone(), env.st.clone(), TestObserver::new())
        .expect("runtime reopens immediately after shutdown while old Arc is alive");
    assert_eq!(reopened.fetch_devices().unwrap().len(), 1);
    reopened.shutdown();
    drop(old);
}

#[test]
fn initial_device_locked_and_ordered_unlock_and_error_mappings() {
    let (_tmp, db, st) = temp_paths();
    let obs = TestObserver::new();
    let rt = Mc1Runtime::open(db, st, Arc::clone(&obs) as _, TestSecretStore::new(), true).unwrap();
    assert!(matches!(
        block_on(rt.read_radio_wifi_credentials(clk(100, UNIX))),
        Err(FfiError::DeviceLocked)
    ));
    rt.notify_protected_data_available();
    assert!(matches!(
        block_on(rt.read_radio_wifi_credentials(clk(110, UNIX))),
        Err(FfiError::NotConnected)
    ));
    rt.dispatch_session_action(
        FfiSessionAction::SetDmSendBudget {
            direct_attempts: 3,
            flood_attempts: 2,
        },
        clk(120, UNIX),
    )
    .unwrap();
    rt.shutdown();

    let io_full = std::io::Error::from(std::io::ErrorKind::StorageFull);
    assert!(matches!(FfiError::from(io_full), FfiError::DiskFull));
    assert!(matches!(
        FfiError::from(mc1_store::StorageError::Io(std::io::Error::from(
            std::io::ErrorKind::StorageFull
        ))),
        FfiError::DiskFull
    ));
    assert!(matches!(
        FfiError::from(mc1_store::BackupError::Io(std::io::Error::from(
            std::io::ErrorKind::StorageFull
        ))),
        FfiError::DiskFull
    ));
}

fn build_test_backup(
    root: &std::path::Path,
    sub: &str,
    rid: [u8; 16],
    pk_byte: u8,
    name: &str,
    msg_count: usize,
) -> String {
    use mc1_store::backup::dto::{DeviceDto, MessageDto};
    use mc1_store::backup::export::{ExportMetadata, export_backup_to_path};
    use mc1_store::db::{SqliteStore, StoragePaths};

    let base = root.join(sub);
    let store = SqliteStore::open(StoragePaths::new(base.join("db"), base.join("st"))).unwrap();
    store
        .save_device(&DeviceDto {
            radio_id: rid,
            public_key: vec![pk_byte; 32],
            node_name: name.to_owned(),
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
            pairing_state: mc1_store::backup::dto::PairingState::Paired,
            ocv_preset: None,
            applied_radio_preset_id: None,
            custom_ocv_array_string: None,
            endpoints: vec![],
            known_regions: vec![],
            config_updated_at_ms: 0,
            user_updated_at_ms: 0,
        })
        .unwrap();
    if msg_count > 0 {
        let cid = store
            .save_contact_from_frame(
                rid,
                &meshcore::MeshContact {
                    public_key: [pk_byte.wrapping_add(1); 32],
                    contact_type: ContactType::Chat,
                    flags: meshcore::ContactFlags(0),
                    out_path: meshcore::MeshPath::flood(),
                    advertised_name: "LockPeer".into(),
                    last_advertisement_secs: UNIX,
                    latitude_e6: 0,
                    longitude_e6: 0,
                    last_modified_secs: UNIX,
                },
            )
            .unwrap()
            .0;
        let pad = "z".repeat(4096);
        for i in 0..msg_count {
            let mut mid = [0u8; 16];
            mid[..8].copy_from_slice(&(i as u64 + 1).to_le_bytes());
            mid[8..].copy_from_slice(&[pk_byte; 8]);
            let ts = UNIX + i as u32;
            store
                .save_message(&MessageDto {
                    ack_code: None,
                    admitted_seq: 0,
                    channel_id: None,
                    contact_id: Some(cid),
                    contains_self_mention: false,
                    created_at_ms: i64::from(ts) * 1_000,
                    deduplication_key: Some(format!("lock-dm-{i}")),
                    direction: 0,
                    failure_seen: false,
                    has_inline_media: false,
                    has_wire_send_time: true,
                    heard_repeats: 0,
                    id: mid,
                    link_preview_fetched: false,
                    link_preview_icon_data: None,
                    link_preview_image_data: None,
                    link_preview_title: None,
                    link_preview_url: None,
                    max_retry_attempts: 0,
                    media_blob: None,
                    media_sha256: None,
                    mention_seen: false,
                    path_length: 0,
                    path_nodes: None,
                    payload_kind: mc1_store::backup::dto::MessagePayloadKind::Text,
                    radio_id: rid,
                    reaction_summary: None,
                    region_scope: None,
                    region_scope_matches: vec![],
                    reply_to_id: None,
                    retry_attempt: 0,
                    round_trip_time: None,
                    route_type: None,
                    rssi: None,
                    send_count: 0,
                    sender_key_prefix: None,
                    sender_node_name: Some("LockPeer".into()),
                    sender_timestamp: Some(ts),
                    snr: None,
                    sort_date_ms: i64::from(ts) * 1_000,
                    status: mc1_store::backup::dto::MessageStatus::Received,
                    text: format!("lock-msg-{i:05}-{pad}"),
                    text_type: 0,
                    timestamp: ts,
                    timestamp_corrected: false,
                    transport_raw_value: Some(0),
                    updated_at_ms: 0,
                })
                .unwrap();
        }
    }
    let bp = base.join("backup.mc1backup");
    export_backup_to_path(
        &store,
        &bp,
        &ExportMetadata {
            export_date: f64::from(UNIX + 200),
            app_version: "2.0.0".into(),
            app_build: "200".into(),
            user_defaults: None,
        },
        &AtomicBool::new(false),
    )
    .unwrap();
    bp.to_string_lossy().into_owned()
}

#[test]
fn handle_device_locked_aborts_inflight_backup_commit_without_deadlock_and_fails_closed() {
    use std::path::Path;

    let env = TestEnv::open();
    let pre = env.connect([0x61; 16], [0x62; 32], "PreExisting", 4);
    env.rt
        .transport_disconnected(
            pre.generation,
            mc1_ffi::events::LinkDropReason::LocalDisconnect,
            clk(5_000, UNIX + 3000),
        )
        .unwrap();

    let large_path = build_test_backup(
        env.tmp.path(),
        "large",
        [0x63; 16],
        0x64,
        "AbortedRadio",
        3_000,
    );
    let small_path = build_test_backup(
        env.tmp.path(),
        "small",
        [0x67; 16],
        0x68,
        "PostUnlockRadio",
        0,
    );

    let small_staged = env
        .rt
        .stage_backup_from_path(small_path, FfiCancelToken::new())
        .unwrap();
    let large_staged = env
        .rt
        .stage_backup_from_path(large_path, FfiCancelToken::new())
        .unwrap();

    env.rt
        .prepare_for_background(2_000, 5_010, UNIX + 3001)
        .unwrap();
    let wal_path = Path::new(&env.db).join("mc1.sqlite-wal");
    let wal_before = std::fs::metadata(&wal_path).map(|m| m.len()).unwrap_or(0);

    let rt_commit = Arc::clone(&env.rt);
    let commit_handle = thread::spawn(move || {
        rt_commit.commit_staged_backup(large_staged, UNIX + 3010, None, FfiCancelToken::new())
    });

    let mut wal_grew = false;
    let dl = Instant::now() + Duration::from_secs(10);
    while Instant::now() < dl {
        let wal_now = std::fs::metadata(&wal_path).map(|m| m.len()).unwrap_or(0);
        if wal_now > wal_before.saturating_add(256 * 1024) {
            wal_grew = true;
            break;
        }
        thread::sleep(Duration::from_micros(200));
    }

    env.rt
        .handle_device_locked(5_020, UNIX + 3011)
        .expect("handle_device_locked must interrupt active commit and complete without deadlock");

    let commit_res = commit_handle.join().unwrap();
    assert!(
        wal_grew,
        "positive witness: SQLite WAL must grow during commit before device lock fires"
    );
    assert!(
        matches!(
            commit_res,
            Err(FfiError::DeviceLocked | FfiError::Cancelled)
        ),
        "expected DeviceLocked or Cancelled after lock abort, got {commit_res:?}"
    );

    let devices_after_abort = env.rt.fetch_devices().unwrap();
    assert_eq!(devices_after_abort.len(), 1);
    assert_eq!(devices_after_abort[0].radio_id, pre.radio_id.0);
    assert_eq!(devices_after_abort[0].node_name, "PreExisting");

    assert!(matches!(
        env.rt.commit_staged_backup(
            Arc::clone(&small_staged),
            UNIX + 3012,
            None,
            FfiCancelToken::new(),
        ),
        Err(FfiError::DeviceLocked)
    ));
    assert_eq!(env.rt.fetch_devices().unwrap().len(), 1);

    env.rt.notify_protected_data_available();
    let post_unlock = env
        .rt
        .commit_staged_backup(small_staged, UNIX + 3013, None, FfiCancelToken::new())
        .expect("unconsumed staged backup commits cleanly after unlock");
    assert_eq!(post_unlock.total_inserted, 1);
    assert_eq!(env.rt.fetch_devices().unwrap().len(), 2);

    env.rt.shutdown();
}

#[test]
fn prepare_for_background_interrupts_inflight_backup_commit_and_rolls_back() {
    use std::path::Path;

    let env = TestEnv::open();
    let pre = env.connect([0x71; 16], [0x72; 32], "PreExisting", 4);
    env.rt
        .transport_disconnected(
            pre.generation,
            mc1_ffi::events::LinkDropReason::LocalDisconnect,
            clk(5_000, UNIX + 3000),
        )
        .unwrap();

    let large_path = build_test_backup(
        env.tmp.path(),
        "bg-large",
        [0x73; 16],
        0x74,
        "BgAbortedRadio",
        3_000,
    );
    let large_staged = env
        .rt
        .stage_backup_from_path(large_path, FfiCancelToken::new())
        .unwrap();

    env.rt
        .prepare_for_background(2_000, 5_010, UNIX + 3001)
        .unwrap();
    let wal_path = Path::new(&env.db).join("mc1.sqlite-wal");
    let wal_before = std::fs::metadata(&wal_path).map(|m| m.len()).unwrap_or(0);

    let rt_commit = Arc::clone(&env.rt);
    let commit_handle = thread::spawn(move || {
        rt_commit.commit_staged_backup(large_staged, UNIX + 3010, None, FfiCancelToken::new())
    });

    let mut wal_grew = false;
    let dl = Instant::now() + Duration::from_secs(10);
    while Instant::now() < dl {
        let wal_now = std::fs::metadata(&wal_path).map(|m| m.len()).unwrap_or(0);
        if wal_now > wal_before.saturating_add(256 * 1024) {
            wal_grew = true;
            break;
        }
        thread::sleep(Duration::from_micros(200));
    }

    let bg_report = env
        .rt
        .prepare_for_background(2_000, 5_020, UNIX + 3011)
        .expect("prepare_for_background must interrupt active backup commit and complete cleanly");
    assert_eq!(bg_report.busy, 0);

    let commit_res = commit_handle.join().unwrap();
    assert!(
        wal_grew,
        "positive witness: SQLite WAL must grow during commit before prepare_for_background fires"
    );
    assert!(
        matches!(commit_res, Err(FfiError::Cancelled)),
        "expected Cancelled after background interruption, got {commit_res:?}"
    );

    let devices_after_abort = env.rt.fetch_devices().unwrap();
    assert_eq!(devices_after_abort.len(), 1);
    assert_eq!(devices_after_abort[0].radio_id, pre.radio_id.0);
    assert_eq!(devices_after_abort[0].node_name, "PreExisting");

    env.rt.shutdown();
}

fn reply_remote_cli_text(
    env: &TestEnv,
    generation: u64,
    peer_pk: [u8; 32],
    reply_text: &str,
    mono: u64,
    unix: u32,
) {
    let (_, _, cli_frame) = env.reply(
        Some(CommandCode::SendMessage),
        vec![msg_sent([1, 2, 3, 4], 1_000)],
        mono,
        unix,
    );
    let wire_prefix = std::str::from_utf8(&cli_frame[13..])
        .ok()
        .and_then(|txt| meshcore::split_echoed_prefix(txt).map(|(p, _)| p.to_owned()))
        .unwrap_or_default();
    let mut frame = vec![ResponseCode::ContactMessageReceivedV3.as_byte(), 12, 0, 0];
    frame.extend_from_slice(&peer_pk[..6]);
    frame.push(0x01);
    frame.push(meshcore::TextType::CliData.as_byte());
    frame.extend_from_slice(&(unix + 1).to_le_bytes());
    frame.extend_from_slice(format!("{wire_prefix}{reply_text}").as_bytes());
    env.rt
        .inbound_frame(generation, frame, clk(mono + 5, unix))
        .unwrap();
}

#[test]
fn typed_secret_cli_ops_reject_when_locked_zeroize_on_lock_epoch_and_delete_secret_on_password_rotation()
 {
    use mc1_app::SecretScope;

    let env = TestEnv::open();
    let r = env.connect([0x8C; 16], [0x8D; 32], "TypedSecretRadio", 4);
    let room_pk = [0x9C; 32];
    env.add_contact(
        room_pk,
        ContactType::Room,
        "OpsRoom",
        vec![],
        2_500,
        UNIX + 5,
    );
    let room_contact = env
        .rt
        .fetch_contact(FfiContactQuery::ByPublicKey {
            radio_id: r.radio_id,
            public_key: room_pk.to_vec(),
        })
        .unwrap()
        .unwrap();
    env.clear();

    let login_h = env.spawn_op(move |rt| async move {
        rt.login_remote(
            FfiRemoteLoginTarget::JoinRoom {
                contact_id: room_contact.id,
                password: LoginPasswordSource::Explicit(SecretString::new("old-admin-pw")),
                password_persistence: LoginPasswordPersistence::StoreOrDelete { remember: true },
                use_flood_override: false,
            },
            None,
            clk(3_000, UNIX + 10),
            None,
        )
        .await
    });
    env.reply(
        Some(CommandCode::SendLogin),
        vec![msg_sent([1, 2, 3, 4], 1_000)],
        3_005,
        UNIX + 10,
    );
    let mut login_ok = vec![0x85, 0x01];
    login_ok.extend_from_slice(&room_pk[..6]);
    login_ok.extend_from_slice(&[0x02, 0x01]);
    env.rt
        .inbound_frame(r.generation, login_ok, clk(3_010, UNIX + 10))
        .unwrap();
    let target_id = login_h.join().unwrap().unwrap().id;
    env.secrets
        .insert(SecretScope::RemoteAdmin, room_pk, "old-admin-pw");
    env.secrets
        .insert(SecretScope::RoomMember, room_pk, "old-room-pw");
    env.clear();

    // 1. All three secret typed CLI ops reject immediately when device is locked.
    env.rt.handle_device_locked(3_050, UNIX + 11).unwrap();
    assert!(matches!(
        block_on(
            env.rt
                .get_room_guest_password(target_id, clk(3_060, UNIX + 12), None)
        ),
        Err(FfiError::DeviceLocked)
    ));
    assert!(matches!(
        block_on(env.rt.set_room_guest_password(
            target_id,
            SecretString::new("guest-new"),
            clk(3_061, UNIX + 12),
            None,
        )),
        Err(FfiError::DeviceLocked)
    ));
    assert!(matches!(
        block_on(env.rt.change_remote_admin_password(
            target_id,
            SecretString::new("admin-new"),
            clk(3_062, UNIX + 12),
            None,
        )),
        Err(FfiError::DeviceLocked)
    ));
    env.rt.notify_protected_data_available();
    env.clear();

    // 2. Queued GetRoomGuestPassword completion behind paused observer scrubs & fails DeviceLocked on lock.
    let mut guest_fut = Box::pin(env.rt.get_room_guest_password(
        target_id,
        clk(3_100, UNIX + 15),
        None,
    ));
    let waker = std::task::Waker::noop();
    let mut cx = std::task::Context::from_waker(waker);
    assert!(guest_fut.as_mut().poll(&mut cx).is_pending());

    let (_, _, cli_frame) = env.reply(
        Some(CommandCode::SendMessage),
        vec![msg_sent([5, 6, 7, 8], 1_000)],
        3_105,
        UNIX + 15,
    );
    let wire_prefix = std::str::from_utf8(&cli_frame[13..])
        .ok()
        .and_then(|txt| meshcore::split_echoed_prefix(txt).map(|(p, _)| p.to_owned()))
        .unwrap_or_default();

    env.obs.pause();
    env.rt
        .inbound_frame(
            r.generation,
            vec![ResponseCode::Battery.as_byte(), 0x10, 0x0E],
            clk(3_110, UNIX + 15),
        )
        .unwrap();
    assert!(env.obs.wait_paused());

    let mut guest_reply = vec![ResponseCode::ContactMessageReceivedV3.as_byte(), 12, 0, 0];
    guest_reply.extend_from_slice(&room_pk[..6]);
    guest_reply.push(0x01);
    guest_reply.push(meshcore::TextType::CliData.as_byte());
    guest_reply.extend_from_slice(&(UNIX + 16).to_le_bytes());
    guest_reply.extend_from_slice(format!("{wire_prefix}> s3cr3t-guest").as_bytes());
    env.rt
        .inbound_frame(r.generation, guest_reply, clk(3_115, UNIX + 15))
        .unwrap();
    assert!(guest_fut.as_mut().poll(&mut cx).is_pending());

    env.rt.handle_device_locked(3_120, UNIX + 16).unwrap();
    env.obs.resume();
    assert!(matches!(block_on(guest_fut), Err(FfiError::DeviceLocked)));

    // 3. Unlocked GetRoomGuestPassword returns SecretString, and ChangeAdminPassword deletes stored RemoteAdmin secret.
    env.rt.notify_protected_data_available();
    env.clear();
    let unlocked_guest_h = env.spawn_op(move |rt| async move {
        rt.get_room_guest_password(target_id, clk(3_200, UNIX + 20), None)
            .await
    });
    reply_remote_cli_text(
        &env,
        r.generation,
        room_pk,
        "> s3cr3t-guest",
        3_205,
        UNIX + 20,
    );
    let guest_pw = unlocked_guest_h.join().unwrap().unwrap();
    assert_eq!(guest_pw.as_str(), "s3cr3t-guest");

    assert_eq!(
        env.secrets
            .get(SecretScope::RemoteAdmin, room_pk)
            .as_deref(),
        Some("old-admin-pw")
    );
    let rotate_h = env.spawn_op(move |rt| async move {
        rt.change_remote_admin_password(
            target_id,
            SecretString::new("rotated-admin"),
            clk(3_250, UNIX + 25),
            None,
        )
        .await
    });
    reply_remote_cli_text(
        &env,
        r.generation,
        room_pk,
        "password now: rotated-admin",
        3_255,
        UNIX + 25,
    );
    rotate_h.join().unwrap().unwrap();
    assert_eq!(env.secrets.get(SecretScope::RoomMember, room_pk), None);
    assert_eq!(
        env.secrets
            .get(SecretScope::RemoteAdmin, room_pk)
            .as_deref(),
        Some("old-admin-pw")
    );
    env.rt.shutdown();
}

#[test]
fn rx_log_streaming_gate_splits_pulses_from_entries_and_avoids_spurious_dirty_scopes() {
    let env = TestEnv::open();
    let r = env.connect([0x8E; 16], [0x8F; 32], "PulseRadio", 4);
    env.clear();

    // Default: rx_log_streaming_enabled == false.
    let mut pkt1 = vec![0x88, 20, (-70i8) as u8, 0x11, 0x00];
    pkt1.extend_from_slice(&[0x15; 32]);
    env.rt
        .inbound_frame(r.generation, pkt1, clk(4_000, UNIX + 100))
        .unwrap();
    let b1 = env
        .obs
        .wait_batch(|b| !b.rx_pulses.is_empty())
        .expect("pulse batch with streaming disabled");
    assert_eq!(b1.rx_pulses.len(), 1);
    assert_eq!(b1.rx_pulses[0].radio_id, r.radio_id);
    assert_eq!(
        b1.rx_pulses[0].received_at_ms,
        i64::from(UNIX + 100) * 1_000
    );
    assert!(b1.rx_log_entries.is_empty());
    assert_eq!(b1.union_dirty_scopes_bits() & DIRTY_RX, 0);
    assert!(
        !b1.events
            .iter()
            .any(|e| matches!(e, PushEvent::RxLogEntryRecorded { .. }))
    );

    // Enable streaming: subsequent packet emits both rx_pulses and rx_log_entries without spurious DIRTY_RX.
    env.clear();
    env.rt.set_rx_log_streaming_enabled(true);
    let mut pkt2 = vec![0x88, 24, (-65i8) as u8, 0x11, 0x00];
    pkt2.extend_from_slice(&[0x16; 32]);
    env.rt
        .inbound_frame(r.generation, pkt2, clk(4_010, UNIX + 101))
        .unwrap();
    let b2 = env
        .obs
        .wait_batch(|b| !b.rx_log_entries.is_empty())
        .expect("entry batch with streaming enabled");
    assert_eq!(b2.rx_pulses.len(), 1);
    assert_eq!(b2.rx_log_entries.len(), 1);
    assert_eq!(b2.rx_pulses[0].entry_id, b2.rx_log_entries[0].id);
    assert_eq!(b2.union_dirty_scopes_bits() & DIRTY_RX, 0);

    // Disable streaming again: subsequent packet emits pulse only.
    env.clear();
    env.rt.set_rx_log_streaming_enabled(false);
    let mut pkt3 = vec![0x88, 28, (-60i8) as u8, 0x11, 0x00];
    pkt3.extend_from_slice(&[0x17; 32]);
    env.rt
        .inbound_frame(r.generation, pkt3, clk(4_020, UNIX + 102))
        .unwrap();
    let b3 = env
        .obs
        .wait_batch(|b| !b.rx_pulses.is_empty())
        .expect("pulse batch after disabling streaming");
    assert_eq!(b3.rx_pulses.len(), 1);
    assert!(b3.rx_log_entries.is_empty());
    assert_eq!(b3.union_dirty_scopes_bits() & DIRTY_RX, 0);

    env.rt.shutdown();
}
