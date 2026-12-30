use crate::common::raw::{
    ack_writes, clock, complete_handshake, device_info_frame, err_frame,
    is_remote_session_connected, open_engine, rx, seed_connected_remote_session, seed_device,
    seed_pubkey, seed_uuid, seed_vcontact, self_info_frame, tick,
};
use mc1_app::{EngineConnectionState, EngineEffect, EngineInput};
use mc1_codecs::RadioId;
use mc1_store::backup::dto::{BluetoothAddress, RadioEndpoint, WifiEndpoint};
use std::sync::Arc;

fn has_ble(dev: &mc1_store::backup::dto::DeviceDto, periph: [u8; 16]) -> bool {
    dev.bluetooth_address() == Some(BluetoothAddress::CoreBluetoothUuid(periph))
}

#[test]
fn handshake_flood_scope_gating_ble_update_and_startup_hydration_ordering() {
    let (_d, store, mut e) = open_engine();
    let (p1, p2, p3, pk) = (
        seed_uuid(101),
        seed_uuid(102),
        seed_uuid(103),
        seed_pubkey(0x11),
    );
    let ble = |n: &str, u| {
        Some(RadioEndpoint::Bluetooth {
            address: BluetoothAddress::CoreBluetoothUuid(u),
            display_name: Some(n.into()),
        })
    };
    let (g1, eff1, op1) =
        complete_handshake(&mut e, pk, "Radio-1", 11, ble("Radio-1", p1), clock(0, 0));
    assert!(op1.contains(&0x01) && op1.contains(&0x16) && op1.contains(&0x36));
    assert!(eff1.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
            EngineConnectionState::Syncing {
                generation,
                public_key,
                endpoint,
                capabilities,
                ..
            }
        )) if *generation == g1
            && public_key.0 == pk
            && *endpoint == ble("Radio-1", p1)
            && capabilities.firmware_version == 11
            && capabilities.max_contacts == 100
            && capabilities.max_channels == 8
    )));
    assert!(eff1.iter().any(|x| matches!(
        x,
        EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
            EngineConnectionState::Ready {
                generation,
                public_key,
                endpoint,
                capabilities,
                ..
            }
        )) if *generation == g1
            && public_key.0 == pk
            && *endpoint == ble("Radio-1", p1)
            && capabilities.firmware_version == 11
            && capabilities.max_contacts == 100
            && capabilities.max_channels == 8
    )));
    let a1 = e.active().unwrap();
    let rid = a1.radio_id().unwrap();
    let st = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert!(has_ble(&st, p1) && st.radio_id == rid.0);

    let disc = e
        .step(
            EngineInput::TransportDisconnected {
                generation: g1,
                reason: mc1_app::LinkDropReason::BondLost,
            },
            clock(500, 1),
        )
        .unwrap();
    assert!(disc.contains(&EngineEffect::Push(
        mc1_app::PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected {
            generation: Some(g1),
            reason: Some(mc1_app::LinkDropReason::BondLost),
        })
    )));

    let (_, _, op2) = complete_handshake(
        &mut e,
        pk,
        "Radio-1",
        7,
        ble("Radio-1", p2),
        clock(1_000, 10),
    );
    assert!(!op2.contains(&0x36));
    let a2 = e.active().unwrap();
    assert_eq!(a2.radio_id(), Some(rid));
    assert!(has_ble(
        &store.fetch_device_by_radio_id(rid.0).unwrap().unwrap(),
        p2
    ));

    let wifi = Some(RadioEndpoint::Wifi(WifiEndpoint {
        display_name: Some("WiFi".into()),
        host: "10.0.0.5".into(),
        port: 5000,
    }));
    let _ = complete_handshake(&mut e, pk, "Radio-1", 7, wifi, clock(1_500, 11));
    let after_wifi = store.fetch_device_by_radio_id(rid.0).unwrap().unwrap();
    assert!(
        store.fetch_devices().unwrap().len() == 1
            && has_ble(&after_wifi, p2)
            && after_wifi.endpoints.iter().any(
                |ep| matches!(ep, RadioEndpoint::Wifi(w) if w.host == "10.0.0.5" && w.port == 5000)
            )
    );

    let mut fresh = mc1_app::AppEngine::new(Arc::clone(&store));
    let sid = seed_uuid(300);
    seed_connected_remote_session(&store, &mut fresh, sid, rid, seed_pubkey(0x88));
    let vk_src = seed_vcontact(&store, rid, pk);
    let _ = complete_handshake(&mut fresh, pk, "Radio-1", 7, None, clock(1_600, 11));
    assert!(
        is_remote_session_connected(&fresh, sid)
            && store
                .fetch_contact_without_avatar_by_public_key(rid.0, &vk_src)
                .unwrap()
                .is_some()
    );

    let (rot_pk, g_rid, g_sid) = (seed_pubkey(0x99), RadioId(seed_uuid(302)), seed_uuid(303));
    store
        .save_device(&seed_device(g_rid.0, rot_pk, "Ghost-Rotated"))
        .unwrap();
    seed_connected_remote_session(&store, &mut fresh, g_sid, g_rid, seed_pubkey(0x89));
    let vk_ghost = seed_vcontact(&store, g_rid, pk);
    let _ = complete_handshake(
        &mut fresh,
        rot_pk,
        "Radio-1-Rotated",
        7,
        ble("Radio-1-Rotated", p2),
        clock(1_700, 11),
    );
    assert!(
        !is_remote_session_connected(&fresh, sid) && !is_remote_session_connected(&fresh, g_sid)
    );
    assert!(
        store
            .fetch_contact_without_avatar_by_public_key(rid.0, &vk_src)
            .unwrap()
            .is_some()
            && store
                .fetch_contact_without_avatar_by_public_key(g_rid.0, &vk_ghost)
                .unwrap()
                .is_none()
    );

    let _ = complete_handshake(
        &mut e,
        pk,
        "Radio-1",
        7,
        ble("Radio-1", p2),
        clock(1_800, 11),
    );
    assert_eq!(e.active().unwrap().radio_id(), Some(rid));
    let _ = e
        .step(
            EngineInput::DisconnectRequested {
                fail_pending_acks: true,
            },
            clock(2_000, 12),
        )
        .unwrap();
    assert!(e.active().is_none());

    let eff_t = e
        .step(
            EngineInput::TransportConnected {
                endpoint: None,
                utc_offset_secs: None,
            },
            clock(5_000, 20),
        )
        .unwrap();
    let t_gen = e.active().unwrap().generation();
    let _ = ack_writes(&mut e, &eff_t, clock(5_000, 20));
    let dl = e.next_deadline().expect("start deadline");
    assert!(tick(&mut e, clock(dl.0 - 1, 20)).is_empty() && e.active().is_some());
    assert!(
        tick(&mut e, clock(dl.0, 28)).contains(&EngineEffect::Push(
            mc1_app::PushEvent::ConnectionStateChanged(EngineConnectionState::Disconnected {
                generation: Some(t_gen),
                reason: None,
            })
        )) && e.active().is_none()
    );

    let eff_fs = e
        .step(
            EngineInput::TransportConnected {
                endpoint: None,
                utc_offset_secs: None,
            },
            clock(20_000, 30),
        )
        .unwrap();
    let fg = e.active().unwrap().generation();
    let _ = ack_writes(&mut e, &eff_fs, clock(20_000, 30));
    let e_di = rx(&mut e, fg, device_info_frame(11, 100, 8), clock(20_010, 30));
    let _ = ack_writes(&mut e, &e_di, clock(20_010, 30));
    let e_si = rx(
        &mut e,
        fg,
        self_info_frame(pk, "Radio-1"),
        clock(20_020, 30),
    );
    assert!(e_si.iter().any(
        |x| matches!(x, EngineEffect::Transport(mc1_app::TransportDirective::SendFrame { bytes, .. }) if bytes.first() == Some(&0x36))
    ));
    let _ = ack_writes(&mut e, &e_si, clock(20_020, 30));
    let e_err = rx(&mut e, fg, err_frame(0x04), clock(20_030, 30));
    assert!(
        !e_err.iter().any(|x| matches!(
            x,
            EngineEffect::Push(mc1_app::PushEvent::ConnectionStateChanged(
                EngineConnectionState::Disconnected { .. }
            ))
        )) && e.active().is_some()
    );
    let _ = e
        .step(
            EngineInput::TransportDisconnected {
                generation: fg,
                reason: mc1_app::LinkDropReason::ConnectionLost,
            },
            clock(20_040, 30),
        )
        .unwrap();
    assert!(e.active().is_none());

    let blocked_pk = seed_pubkey(0x98);
    let blocked_rid = seed_uuid(191);
    store
        .save_device(&seed_device(blocked_rid, blocked_pk, "Ghost-Blocked"))
        .unwrap();
    let _ = store.begin_radio_erase(blocked_rid, false).unwrap();
    let eff_r = e
        .step(
            EngineInput::TransportConnected {
                endpoint: ble("Radio-1-Rotated", p3),
                utc_offset_secs: None,
            },
            clock(21_000, 31),
        )
        .unwrap();
    let rg = e.active().unwrap().generation();
    let _ = ack_writes(&mut e, &eff_r, clock(21_000, 31));
    let e_di = rx(&mut e, rg, device_info_frame(7, 100, 8), clock(21_010, 31));
    let _ = ack_writes(&mut e, &e_di, clock(21_010, 31));
    assert!(
        e.step(
            EngineInput::InboundFrame {
                generation: rg,
                bytes: self_info_frame(blocked_pk, "Radio-1")
            },
            clock(21_020, 31)
        )
        .is_err()
    );
    assert!(
        e.active().is_none()
            && has_ble(&store.fetch_device_by_radio_id(rid.0).unwrap().unwrap(), p2)
    );
}
